#!/usr/bin/env python3
"""The M8 "online payments" checklist (docs/milestones/M8-online-payments.md), run against the Compose
demo after the earlier milestones' checks.

A shop's online order opens the processor's hosted checkout (PR8, ADR 0042). A Cais customer pays
€45.00 with their card and its security code, proves it's them with the bank's code (mocked 3-D
Secure), and saves the card. The shop ships the order and captures the payment, once. A second order
pays with the saved card: a network token, no card number and no code. Every step is retried and is
a replay; Cais holds exactly what was paid.

    docker compose -p four-party-demo -f platform/compose/compose.yaml --profile demo up -d --build
    python tools/demo/m8_check.py

Env: the variables of m1_check.py. Standard library only. Exits non-zero on the first failed check.
"""

import sys
import uuid

from m1_check import NEOBANK, TERMINAL, TILL, Customer, call, eventually, expect

CODE = "123456"  # the development checkout's 3-D Secure code (processor.checkout.challenge-code)


def open_online(amount_minor, customer_ref):
    """What the till does for an online order: an ONLINE session for the shop's customer."""
    status, session, _ = call("POST", f"{TILL}/api/v1/terminal-sessions",
                              {"amount": {"amountMinor": amount_minor, "currency": "EUR"},
                               "returnUrl": f"{TILL}/done", "channel": "ONLINE", "customerRef": customer_ref},
                              key=str(uuid.uuid4()))
    expect(status == 201 and session["channel"] == "ONLINE",
           f"the shop opens an online checkout for {amount_minor / 100:.2f}", session)
    return session


def checkout(session, body, attempt):
    """What the checkout page does."""
    token = session["url"].split("#", 1)[1]
    return call("POST", f"{TERMINAL}/terminal/v1/sessions/{session['id']}/payments", body, token, attempt)


def view(session):
    token = session["url"].split("#", 1)[1]
    return call("GET", f"{TERMINAL}/terminal/v1/sessions/{session['id']}", token=token)[1]


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    print("Setting up a Cais customer")
    ana = Customer()
    details = call("GET", f"{NEOBANK}/v1/cards/{ana.card_id}/details", token=ana.token)[1]
    card = {**ana.card, "cvv": details["cvv"]}
    shopper = f"m8-{uuid.uuid4().hex[:12]}"  # the shop's own id for Ana
    before = len(ana.card_payments())

    print("1. Checkout: the card, its security code, and the bank's code")
    order = open_online(4_500, shopper)
    expect(view(order)["savedCards"] == [], "no saved cards yet")
    paying = {"card": card, "entryMode": "ECOMMERCE", "saveCard": True}
    status, asked, _ = checkout(order, paying, "order-1")
    expect(status == 422 and asked["code"] == "AUTHENTICATION_REQUIRED", "€45 needs the bank's code", asked)
    expect(len(ana.card_payments()) == before, "nothing reached the bank yet")
    status, wrong, _ = checkout(order, {**paying, "challengeCode": "000000"}, "order-1")
    expect(status == 422 and wrong["code"] == "AUTHENTICATION_FAILED", "a wrong code is refused", wrong)
    expect(view(order)["attemptsLeft"] == 4, "and uses up an attempt")
    status, paid, _ = checkout(order, {**paying, "challengeCode": CODE}, "order-1")
    expect(status == 201 and paid["status"] == "COMPLETED", "the right code pays", paid)
    expect(paid["payment"]["status"] == "AUTHORIZED", "authorized, not captured: the shop hasn't shipped")
    saved = paid["savedCards"]
    expect(len(saved) == 1 and saved[0]["last4"] == card["number"][-4:], "the card is saved, by its last four", saved)
    expect("number" not in saved[0] and "token" not in saved[0], "and nothing more is shown of it", saved[0])
    status, again, headers = checkout(order, paying, "order-1")
    expect(status == 201 and headers.get("Idempotent-Replayed") == "true", "a retry is a replay, no code needed")
    expect(len(view(order)["savedCards"]) == 1, "still one saved card")
    expect(eventually(lambda: len(ana.card_payments()) == before + 1, 5), "Cais shows one card payment")
    expect(ana.balance() == 10_000 - 4_500, "€45 is held, once")

    print("2. The shop ships and captures, once")
    payment = paid["payment"]["id"]
    for attempt in ("first", "retry"):
        status, captured, _ = call("POST", f"{TILL}/api/v1/payments/{payment}/capture", key=f"ship-{payment}")
        expect(status == 200 and captured["status"] == "CAPTURED", f"captured ({attempt})", captured)
        expect(captured.get("authentication") == "CHALLENGED", "the payment says the cardholder was challenged")
    status, _, _ = call("GET", f"{TILL}/api/v1/payments/{payment}")
    expect(status == 404, "the till can capture, nothing more", status)

    print("3. Next time: the saved card, no number, no code")
    again = open_online(1_250, shopper)
    offered = view(again)["savedCards"]
    expect([c["id"] for c in offered] == [saved[0]["id"]], "the checkout offers Ana's saved card", offered)
    status, paid, _ = checkout(again, {"savedCardId": saved[0]["id"], "entryMode": "ECOMMERCE"}, "order-2")
    expect(status == 201 and paid["status"] == "COMPLETED", "€12.50 is paid with it", paid)
    expect(paid["payment"]["last4"] == card["number"][-4:], "the receipt shows the card's last four")
    status, other, _ = checkout(open_online(1_250, f"m8-{uuid.uuid4().hex[:12]}"),
                                {"savedCardId": saved[0]["id"], "entryMode": "ECOMMERCE"}, "order-3")
    expect(status == 400, "another shopper can't pay with it", other)

    print("4. Cais: both payments, exactly")
    payments = eventually(lambda: [t for t in ana.card_payments()][:2] if len(ana.card_payments()) == before + 2
                          else None, 5)
    expect(payments and sorted(t["amount"]["amountMinor"] for t in payments) == [-4_500, -1_250]
           or payments and sorted(abs(t["amount"]["amountMinor"]) for t in payments) == [1_250, 4_500],
           "€45.00 and €12.50, from the same card", payments)
    expect(ana.balance() == 10_000 - 4_500 - 1_250, "the balance is exactly €42.50")

    print("M8 checklist passed")


if __name__ == "__main__":
    main()
