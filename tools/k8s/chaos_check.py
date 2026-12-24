#!/usr/bin/env python3
"""Failures under load on Kubernetes: payments keep coming while pods crash (SIGKILL, no warning), the
APIs are rolled, and each product's database crashes. Requests may fail while a pod is gone; what
must hold is the money. Every payment ends in one known state, and the simulator's global invariants
hold across the three products once everything is cleared and settled.

A client that gets no answer does what a real one does: it sends the same request again, with the same
idempotency key, until it gets one. So every payment's final state is known, and nothing is guessed.

Run against the kind-ci overlay (platform/k8s/README.md), which serves the Compose host ports:

    kubectl apply -k platform/k8s/overlays/kind-ci
    python tools/k8s/chaos_check.py

Env: the URLs of tools/demo/m1_check.py, NAMESPACE (default four-party), WORKERS (default 4),
CUSTOMERS (default 16), GAP (seconds between failures, default 20). Standard library only. Exits
non-zero if money doesn't add up or a payment never got an answer.
"""

import json
import os
import random
import subprocess
import sys
import threading
import time
import uuid

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", "demo"))
sys.path.insert(0, os.path.join(HERE, "..", "simulator"))

import simulate  # noqa: E402
from m1_check import expect  # noqa: E402
from m2_check import merchant  # noqa: E402

NAMESPACE = os.environ.get("NAMESPACE", "four-party")
WORKERS = int(os.environ.get("WORKERS", "4"))
CUSTOMERS = int(os.environ.get("CUSTOMERS", "16"))
GAP = float(os.environ.get("GAP", "20"))
GIVE_UP = 180  # seconds one request keeps being resent before the check fails


def kubectl(*args, check=True):
    return subprocess.run(["kubectl", "-n", NAMESPACE, *args], check=check, capture_output=True, text=True)


def sql(product, query):
    """The simulator reads the databases through Compose; here through the StatefulSet's pod."""
    for attempt in range(30):
        out = kubectl("exec", f"{product}-db-0", "--", "psql", "-U", product, "-d", product, "-tAc", query,
                      check=False)
        if out.returncode == 0:
            return out.stdout.strip()
        time.sleep(2)  # the database pod may be coming back from a kill
    raise RuntimeError(f"{product}: {out.stderr.strip()} in: {query}")


simulate.sql = sql  # every simulator helper and invariant now reads the cluster's databases


class Load:
    """Payments on many customers' cards, each authorized, then captured or cancelled."""

    def __init__(self, customers):
        self.customers = customers
        self.stop = threading.Event()
        self.lock = threading.Lock()
        self.payments = []  # (customer index, payment id)
        self.unanswered = 0  # requests that needed at least one resend
        self.errors = []

    def send(self, method, path, body=None):
        """One request, resent with the same key until something answers (never a second payment)."""
        key = str(uuid.uuid4())
        deadline = time.monotonic() + GIVE_UP
        resent = False
        while True:
            try:
                status, answer, _ = merchant(method, path, body, key)
                busy = status == 409 and (answer or {}).get("code") == "IDEMPOTENCY_KEY_IN_PROGRESS"
                if status < 500 and not busy:  # 409 in progress: "try again" (Retry-After), as 5xx
                    if resent:
                        with self.lock:
                            self.unanswered += 1
                    return status, answer
            except Exception:  # refused, reset or timed out: the pod is gone or going
                pass
            resent = True
            if time.monotonic() > deadline:
                raise RuntimeError(f"{method} {path} got no answer for {GIVE_UP} s")
            time.sleep(1)

    def one(self, index, card):
        status, payment = self.send("POST", "/v1/payments", {
            "amount": {"amountMinor": random.randint(10, 60), "currency": "EUR"}, "card": card,
            "entryMode": "CONTACTLESS"})
        if status != 201:
            raise RuntimeError(f"a payment was refused: {status} {payment}")
        with self.lock:
            self.payments.append((index, payment["id"]))
        if payment["status"] != "AUTHORIZED":
            return
        action = "capture" if random.random() < 0.7 else "cancel"
        status, after = self.send("POST", f"/v1/payments/{payment['id']}/{action}")
        if status != 200:
            raise RuntimeError(f"{action} was refused: {status} {after}")

    def run(self, worker):
        mine = [i for i in range(len(self.customers)) if i % WORKERS == worker]
        while not self.stop.is_set():
            index = random.choice(mine)
            try:
                self.one(index, self.customers[index].card)
            except Exception as error:
                with self.lock:
                    self.errors.append(str(error))
                print(f"  FAIL  {error}", flush=True)
                return

    def count(self):
        with self.lock:
            return len(self.payments)


def crash(pod):
    """SIGKILL the pod's main process from its kind node: no preStop, no graceful shutdown, and the
    endpoint stays until readiness fails, so requests reach a dead process. A container restart, as a
    crash or the OOM killer would cause. (`kubectl delete --force` would still shut down gracefully.)"""
    pod = pod.removeprefix("pod/")
    node = kubectl("get", "pod", pod, "-o", "jsonpath={.spec.nodeName}").stdout
    container = kubectl("get", "pod", pod, "-o", "jsonpath={.status.containerStatuses[0].containerID}").stdout
    pid = subprocess.run(["docker", "exec", node, "crictl", "inspect", "-o", "go-template", "--template",
                          "{{.info.pid}}", container.split("://", 1)[1]],
                         check=True, capture_output=True, text=True).stdout.strip()
    subprocess.run(["docker", "exec", node, "kill", "-9", pid], check=True)
    return pod


def pods(name):
    return kubectl("get", "pods", "-l", f"app.kubernetes.io/name={name}", "-o", "name").stdout.split()


def kill_one(name):
    return f"crashed {crash(random.choice(pods(name)))}"


def kill_all(name):
    return "crashed " + ", ".join(crash(pod) for pod in pods(name))


def roll(name):
    kubectl("rollout", "restart", f"deployment/{name}")
    return f"a rolling restart of {name}"


def kill_database(product):
    return f"crashed {crash(f'{product}-db-0')}"


FAILURES = [
    (kill_one, "neobank"), (kill_one, "network"), (kill_one, "processor"),
    (roll, "neobank"), (roll, "network"), (roll, "processor"),
    (kill_database, "neobank"), (kill_database, "network"), (kill_database, "processor"),
    (kill_all, "network"),
]


def settled():
    """Wait until every Deployment and StatefulSet is back at full strength."""
    kubectl("rollout", "status", "statefulset", "--timeout=300s")
    kubectl("rollout", "status", "deployment", "--timeout=600s")
    # Every pod that stays (not one a rollout is removing) ready again: a crashed container restarts in
    # place, which a rollout status doesn't wait for. (`kubectl wait --all` fails on a pod deleted meanwhile.)
    deadline = time.monotonic() + 300
    while True:
        items = json.loads(kubectl("get", "pods", "-o", "json").stdout)["items"]
        waiting = [p["metadata"]["name"] for p in items if not p["metadata"].get("deletionTimestamp")
                   and p.get("status", {}).get("phase") not in ("Succeeded", "Failed")
                   and not any(c["type"] == "Ready" and c["status"] == "True"
                               for c in p.get("status", {}).get("conditions", []))]
        if not waiting:
            return
        expect(time.monotonic() < deadline, "every pod is ready again", waiting)
        time.sleep(2)


def explain(open_holds, since):
    """What each product recorded for a hold Cais still has open, so a failure says why."""
    print(f"{simulate.number('neobank', f'SELECT count(*) {open_holds}')} holds still open at Cais. Clearing so far:")
    print("  processor " + simulate.sql("processor", f"""
        SELECT string_agg(s || ': ' || n, ', ') FROM (SELECT status || '/' || coalesce(clearing_status, '-') AS s,
        count(*) AS n FROM payments WHERE created_at >= '{since}' GROUP BY 1 ORDER BY 1) t"""))
    print("  network   batches to issuers " + simulate.sql("network", f"""
        SELECT coalesce(string_agg(status || ' attempts ' || attempts || ' next ' || next_attempt_at, '; '), 'none')
        FROM issuer_clearing_batches WHERE created_at >= '{since}'"""))
    print("  network   records " + simulate.sql("network", f"SELECT count(*) FROM clearing_records WHERE created_at >= '{since}'"))
    print("  cais      clearings " + simulate.sql("neobank", f"""
        SELECT coalesce(string_agg(outcome || ': ' || n, ', '), 'none') FROM (SELECT outcome, count(*) AS n
        FROM card_clearings WHERE created_at >= '{since}' GROUP BY 1) t"""))
    print("The first ten, and what the others recorded:")
    for row in simulate.sql("neobank", f"SELECT message_id || ' ' || amount_minor || ' ' || created_at {open_holds} LIMIT 10").splitlines():
        message_id = row.split()[0]
        print(f"  cais      {row}")
        network_id = message_id.removeprefix("nw-")
        print("  network   " + simulate.sql("network", f"""
            SELECT a.status || ' ' || coalesce(a.response_code, '-') || ' acquirer message ' || a.acquirer_message_id
                   || ' | acquirer reversal: ' || coalesce((SELECT r.reason || ' ' || r.received_at
                        FROM acquirer_reversals r WHERE r.acquirer_id = a.acquirer_id
                          AND r.original_message_id = a.acquirer_message_id), 'none')
                   || ' | issuer reversal: ' || coalesce((SELECT o.status || ' attempts ' || o.attempts || ' next '
                        || o.next_attempt_at FROM issuer_reversal_outbox o WHERE o.authorization_id = a.id), 'none')
            FROM authorizations a WHERE a.id = '{network_id}'""") or "  no authorization")
        acquirer_message = simulate.sql("network", f"SELECT acquirer_message_id FROM authorizations WHERE id = '{network_id}'")
        if acquirer_message.startswith("pay-"):
            print("  processor " + simulate.sql("processor", f"""
                SELECT p.status || ' | network reversal: ' || coalesce((SELECT o.status || ' attempts ' || o.attempts
                       || ' next ' || o.next_attempt_at FROM network_reversal_outbox o WHERE o.payment_id = p.id), 'none')
                FROM payments p WHERE p.id = '{acquirer_message.removeprefix("pay-")}'"""))


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    run = simulate.Run()
    print(f"Setting up {CUSTOMERS} Cais customers (€100 each)")
    customers = [run.customer()[1] for _ in range(CUSTOMERS)]
    load = Load(customers)
    threads = [threading.Thread(target=load.run, args=(w,), daemon=True) for w in range(WORKERS)]
    for t in threads:
        t.start()
    time.sleep(GAP)
    expect(load.count() > 0 and not load.errors, "payments go through before any failure", load.errors[:3])

    for failure, target in FAILURES:
        before = load.count()
        print(f"Failing: {failure(target)}", flush=True)
        time.sleep(GAP)
        settled()
        expect(not load.errors, "every request got an answer", load.errors[:3])
        print(f"  {load.count() - before} payments meanwhile, {load.unanswered} requests resent so far", flush=True)

    time.sleep(GAP)
    load.stop.set()
    for t in threads:
        t.join(timeout=GIVE_UP + 30)
    expect(not load.errors, "every request got an answer in the end", load.errors[:5])
    print(f"{load.count()} payments, {load.unanswered} requests needed a resend")

    # Every payment has one final state; one still authorized (its capture or cancel never came) is
    # cancelled, as the merchant would.
    unfinished = []
    for index, payment_id in load.payments:
        status, payment = load.send("GET", f"/v1/payments/{payment_id}")
        if status == 200 and payment["status"] == "AUTHORIZED":
            status, payment = load.send("POST", f"/v1/payments/{payment_id}/cancel")
        if status != 200 or payment["status"] not in ("CAPTURED", "CANCELLED", "DECLINED", "FAILED"):
            unfinished.append((payment_id, status, payment))
        elif payment["status"] == "CAPTURED":
            run.captured[index] += payment["capturedAmount"]["amountMinor"]
    expect(not unfinished, f"every one of the {load.count()} payments ends in a final state", unfinished[:5])

    print("Settling everything")
    simulate.settle_all()
    # Clearing and the reversal outboxes (backing off up to 60 s) reach Cais in their own time.
    accounts = ",".join(f"'{simulate.payment_uuid(c.account)}'" for c in customers)
    open_holds = f"FROM card_authorizations WHERE account_id IN ({accounts}) AND status = 'APPROVED'"
    if not simulate.eventually(lambda: simulate.number("neobank", f"SELECT count(*) {open_holds}") == 0, 300, 2):
        explain(open_holds, run.started)
    simulate.invariants(run)
    print(f"Chaos check passed: {len(FAILURES)} failures under load, money adds up")


if __name__ == "__main__":
    t0 = time.monotonic()
    main()
    print(f"({time.monotonic() - t0:.0f} s)")
