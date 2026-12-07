#!/usr/bin/env python3
"""The M1 "tap to pay" checklist (docs/milestones/M1-tap-to-pay.md), run against the Compose demo.

Every step goes through the products' public faces, as people would: a Cais customer signs up, gets
a card and money; the till (through its proxy, ADR 0027) opens a terminal session; the terminal page's
API pays it; the customer's history shows the result. Nothing reads a database.

    docker compose -p four-party-demo -f platform/compose/compose.yaml --profile demo up -d --build
    python tools/demo/m1_check.py

Standard library only. Exits non-zero on the first failed check.
"""

import json
import os
import sys
import time
import urllib.error
import urllib.request
import uuid

NEOBANK = os.environ.get("NEOBANK_URL", "http://localhost:8080")
TILL = os.environ.get("TILL_URL", "http://localhost:5175")
TERMINAL = os.environ.get("TERMINAL_URL", "http://localhost:5174")
PASSWORD = "correct horse battery staple"


def call(method, url, body=None, token=None, key=None):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    if key:
        headers["Idempotency-Key"] = key
    data = json.dumps(body).encode() if body is not None else None
    request = urllib.request.Request(url, data=data, method=method, headers=headers)
    try:
        with urllib.request.urlopen(request, timeout=30) as response:
            text = response.read().decode()
            return response.status, json.loads(text) if text else None, dict(response.headers)
    except urllib.error.HTTPError as error:
        text = error.read().decode()
        return error.code, json.loads(text) if text else None, dict(error.headers)


def expect(condition, what, detail=""):
    if not condition:
        print(f"  FAIL  {what} {detail}")
        sys.exit(1)
    print(f"  ok    {what}")


def eventually(probe, seconds, interval=0.25):
    deadline = time.monotonic() + seconds
    while True:
        value = probe()
        if value or time.monotonic() > deadline:
            return value
        time.sleep(interval)


class Customer:
    """A Cais customer with €100 and a card, made through the neobank's own API."""

    def __init__(self):
        email = f"m1-{uuid.uuid4()}@example.com"
        status, user, _ = call(
            "POST",
            f"{NEOBANK}/v1/users",
            {"email": email, "password": PASSWORD, "firstName": "Ana", "lastName": "Silva",
             "dateOfBirth": "1990-05-17"},
            key=str(uuid.uuid4()),
        )
        expect(status == 201, "a customer signs up", status)
        self.email = email
        self.token = self.log_in()
        active = eventually(
            lambda: call("GET", f"{NEOBANK}/v1/users/me", token=self.token)[1].get("status") == "ACTIVE", 30, 1)
        expect(active, "the identity check approves them")
        self.token = self.log_in()
        self.account = call("GET", f"{NEOBANK}/v1/accounts", token=self.token)[1]["data"][0]["id"]
        status, _, _ = call("POST", f"{NEOBANK}/v1/accounts/{self.account}/top-ups",
                            {"amount": {"amountMinor": 10_000, "currency": "EUR"}}, self.token, str(uuid.uuid4()))
        expect(status in (200, 201), "they add €100", status)
        status, card, _ = call("POST", f"{NEOBANK}/v1/cards", {"name": "Main"}, self.token, str(uuid.uuid4()))
        expect(status == 201, "they get a card", status)
        self.card_id = card["id"]
        details = call("GET", f"{NEOBANK}/v1/cards/{self.card_id}/details", token=self.token)[1]
        self.card = {"number": details["number"], "expMonth": details["expMonth"], "expYear": details["expYear"]}

    def log_in(self):
        status, session, _ = call("POST", f"{NEOBANK}/v1/sessions", {"email": self.email, "password": PASSWORD})
        expect(status == 200, "they log in", status)
        return session["accessToken"]

    def balance(self):
        return call("GET", f"{NEOBANK}/v1/accounts/{self.account}", token=self.token)[1]["balance"]["amountMinor"]

    def card_payments(self):
        page = call("GET", f"{NEOBANK}/v1/accounts/{self.account}/transactions", token=self.token)[1]
        return [t for t in page["data"] if t.get("cardPayment")]

    def update_card(self, body):
        status, _, _ = call("PATCH", f"{NEOBANK}/v1/cards/{self.card_id}", body, self.token)
        expect(status == 200, f"they update the card {body}", status)


def open_session(amount_minor):
    """What the till does: POST through its proxy, which adds the merchant's key."""
    status, session, _ = call("POST", f"{TILL}/api/v1/terminal-sessions",
                              {"amount": {"amountMinor": amount_minor, "currency": "EUR"},
                               "returnUrl": f"{TILL}/done"}, key=str(uuid.uuid4()))
    expect(status == 201, f"the till opens a terminal session for {amount_minor / 100:.2f}", status)
    return session


def pay(session, card, attempt):
    """What the terminal page does when the card is tapped."""
    token = session["url"].split("#", 1)[1]
    return call("POST", f"{TERMINAL}/terminal/v1/sessions/{session['id']}/payments",
                {"card": card, "entryMode": "CONTACTLESS"}, token, attempt)


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    print("Setting up a Cais customer")
    customer = Customer()

    print("1. Happy path: tap to pay, Approved at the till, Pending in the app")
    before = len(customer.card_payments())
    session = open_session(350)
    started = time.monotonic()
    status, paid, _ = pay(session, customer.card, "attempt-1")
    expect(status == 201 and paid["status"] == "COMPLETED", "the terminal shows Approved", paid)
    pending = eventually(lambda: any(t["cardPayment"]["status"] == "PENDING" for t in customer.card_payments()), 1)
    expect(pending, f"the app shows it Pending ({time.monotonic() - started:.2f}s after the tap)")
    status, at_till, _ = call("GET", f"{TILL}/api/v1/terminal-sessions/{session['id']}")
    expect(at_till["status"] == "COMPLETED" and at_till["payment"]["status"] in ("AUTHORIZED", "CAPTURED"),
           "the till reads the session as paid")
    expect(customer.balance() == 10_000 - 350, "€3.50 is held from the balance")

    print("2. Retrying the same request never holds twice")
    status, again, headers = pay(session, customer.card, "attempt-1")
    expect(status == 201 and headers.get("Idempotent-Replayed") == "true", "the retry is a replay")
    expect(len(customer.card_payments()) == before + 1, "still one card payment in the app")
    expect(customer.balance() == 10_000 - 350, "still one hold")

    print("3. Declines")
    status, declined, _ = pay(open_session(50_000), customer.card, "a")
    expect(declined["payment"]["declineReason"] == "INSUFFICIENT_FUNDS", "€500 is declined: insufficient funds (51)")

    customer.update_card({"status": "FROZEN"})
    status, declined, _ = pay(open_session(100), customer.card, "a")
    expect(declined["payment"]["declineReason"] == "CARD_RESTRICTED", "a frozen card is declined (62)",
           declined["payment"])
    customer.update_card({"status": "ACTIVE"})

    customer.update_card({"limits": {"perPaymentMinor": 500}})
    status, declined, _ = pay(open_session(600), customer.card, "a")
    expect(declined["payment"]["declineReason"] == "LIMIT_EXCEEDED", "€6 over a €5 limit is declined (61)",
           declined["payment"])
    customer.update_card({"limits": {"perPaymentMinor": 100_000}})
    expect(customer.balance() == 10_000 - 350, "no decline held anything")

    print("4. A reply lost after approval: the hold is released")
    # Sandbox: the neobank approves amounts ending in .13 and answers after the network's timeout.
    status, lost, _ = pay(open_session(413), customer.card, "a")
    expect(lost["payment"]["declineReason"] == "ISSUER_UNAVAILABLE",
           "the network times out the issuer and the terminal says try again (91)", lost["payment"])
    released = eventually(lambda: any(
        t["amount"]["amountMinor"] == 413 and t["cardPayment"]["status"] == "RELEASED"
        for t in customer.card_payments()), 20, 0.5)
    expect(released, "the app shows the €4.13 payment Released")
    expect(customer.balance() == 10_000 - 350, "the balance is back: nothing stuck")

    print("M1 checks passed.")


if __name__ == "__main__":
    main()
