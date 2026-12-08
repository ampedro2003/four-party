#!/usr/bin/env python3
"""PL4's rolling-deploy check (ADR 0038): card payments keep going, through the till, the terminal page,
the processor, the network and the neobank, while every one of those is restarted in turn. Not one
request may fail, and the customer's balance must be exactly what the approved payments took.

Run against the kind-ci overlay (platform/k8s/README.md), which serves the Compose host ports:

    kubectl apply -k platform/k8s/overlays/kind-ci
    python tools/k8s/rolling_check.py

Env: the URLs of tools/demo/m1_check.py, NAMESPACE (default four-party), WORKERS (default 2).
Standard library only. Exits non-zero if any request failed.
"""

import os
import subprocess
import sys
import threading
import time
import uuid

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "demo"))
from m1_check import NEOBANK, TERMINAL, TILL, Customer, call, expect  # noqa: E402

NAMESPACE = os.environ.get("NAMESPACE", "four-party")
WORKERS = int(os.environ.get("WORKERS", "2"))
RESTARTS = ["neobank", "network", "processor", "till", "terminal"]
AMOUNT = 10  # €0.10: never ends in .13, the sandbox's late answer (M1)
PACE = 0.25  # seconds between one worker's payments: five rollouts take minutes, the money must last
TOP_UPS = 9  # €100 each on top of the customer's first: about €1,000, well under the card's €2,000 a day


class Load:
    """Payments in a loop, each one a till session and a tap, counted as it ends."""

    def __init__(self, card):
        self.card = card
        self.stop = threading.Event()
        self.lock = threading.Lock()
        self.approved = 0
        self.failures = []

    def run(self):
        while not self.stop.is_set():
            outcome = self.one()
            self.stop.wait(PACE)
            with self.lock:
                if outcome is None:
                    self.approved += 1
                else:
                    self.failures.append(outcome)
                    print(f"  FAIL  {outcome}", flush=True)

    def one(self):
        try:
            status, session, _ = call("POST", f"{TILL}/api/v1/terminal-sessions",
                                      {"amount": {"amountMinor": AMOUNT, "currency": "EUR"},
                                       "returnUrl": f"{TILL}/done"}, key=str(uuid.uuid4()))
            if status != 201:
                return f"opening a session: {status} {session}"
            token = session["url"].split("#", 1)[1]
            status, paid, _ = call("POST", f"{TERMINAL}/terminal/v1/sessions/{session['id']}/payments",
                                   {"card": self.card, "entryMode": "CONTACTLESS"}, token, str(uuid.uuid4()))
            if status != 201 or paid.get("status") != "COMPLETED":
                return f"paying: {status} {paid}"
            return None
        except Exception as error:  # a refused or reset connection is a failed request too
            return f"{type(error).__name__}: {error}"

    def count(self):
        with self.lock:
            return self.approved


def kubectl(*args):
    subprocess.run(["kubectl", "-n", NAMESPACE, *args], check=True)


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    print("Setting up a Cais customer")
    customer = Customer()
    for _ in range(TOP_UPS):
        status, _, _ = call("POST", f"{NEOBANK}/v1/accounts/{customer.account}/top-ups",
                            {"amount": {"amountMinor": 10_000, "currency": "EUR"}}, customer.token, str(uuid.uuid4()))
        expect(status in (200, 201), "they add another €100", status)
    start = customer.balance()

    load = Load(customer.card)
    threads = [threading.Thread(target=load.run, daemon=True) for _ in range(WORKERS)]
    for t in threads:
        t.start()
    time.sleep(5)
    expect(load.count() > 0 and not load.failures, "payments go through before any restart", load.failures[:3])

    for name in RESTARTS:
        before = load.count()
        print(f"Restarting {name}", flush=True)
        kubectl("rollout", "restart", f"deployment/{name}")
        kubectl("rollout", "status", f"deployment/{name}", "--timeout=300s")
        time.sleep(3)
        expect(load.count() > before, f"payments went on while {name} rolled ({load.count() - before})")

    load.stop.set()
    for t in threads:
        t.join(timeout=60)
    print(f"{load.count()} payments approved, {len(load.failures)} failed")
    expect(not load.failures, "no request failed during the rolling restarts", load.failures[:5])
    taken = start - customer.balance()
    expect(taken == AMOUNT * load.count(), f"the balance moved by exactly the approved payments ({taken})")
    print("Rolling-restart check passed")


if __name__ == "__main__":
    main()
