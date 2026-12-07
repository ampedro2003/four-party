#!/usr/bin/env python3
"""The M2 "money actually moves" checklist (docs/milestones/M2-money-moves.md), run against the
Compose demo after M1's.

A Cais customer pays €60.00 at the till (captured at once) and €30.00 through the merchant API, of
which €25.00 is captured. The processor clears both; the network delivers them to Cais, where the holds become
completed payments. The network's operator closes a settlement cycle; the processor reads its report,
reconciles it, books it and pays the merchant out, net of its charge. Every step goes through public
APIs, except one: the neobank has no back-office API yet (N7), so its reconciliation result is read
from its database with psql, through docker compose.

    docker compose -p four-party-demo -f platform/compose/compose.yaml --profile demo up -d --build
    python tools/demo/m2_check.py

Env: COMPOSE_PROJECT (default four-party-demo), DASHBOARD_URL (default http://localhost:5176), and the URLs as in m1_check.py. Standard library only.
Exits non-zero on the first failed check.
"""

import os
import subprocess
import sys
import urllib.request
import uuid

from m1_check import Customer, call, eventually, expect, open_session, pay

PROCESSOR = os.environ.get("PROCESSOR_URL", "http://localhost:8082")
NETWORK = os.environ.get("NETWORK_URL", "http://localhost:8081")
DASHBOARD = os.environ.get("DASHBOARD_URL", "http://localhost:5176")
PROJECT = os.environ.get("COMPOSE_PROJECT", "four-party-demo")
MERCHANT_KEY = "sk_dev_coffee_corner_change_me"
OPERATOR_KEY = "dev-operator-key-change-me"  # the development value of both operators' keys


def fee(amount_minor, bps):
    """The network's rule, and the processor's (ADR 0029, ADR 0031): basis points, half up."""
    return (amount_minor * bps + 5000) // 10000


def merchant(method, path, body=None, key=None):
    return call(method, f"{PROCESSOR}{path}", body, MERCHANT_KEY, key)


def neobank_sql(query):
    out = subprocess.run(
        ["docker", "compose", "-p", PROJECT, "-f", "platform/compose/compose.yaml", "exec", "-T", "neobank-db",
         "psql", "-U", "neobank", "-d", "neobank", "-tAc", query],
        capture_output=True, text=True, check=True)
    return out.stdout.strip()


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    print("Setting up a Cais customer")
    customer = Customer()

    print("1. A tap at the till is captured at once; a merchant API payment is captured in part")
    session = open_session(6_000)
    status, paid, _ = pay(session, customer.card, "m2-tap")
    expect(status == 201 and paid["status"] == "COMPLETED", "the terminal shows Approved", paid)
    tapped = paid["payment"]["id"]
    expect(merchant("GET", f"/v1/payments/{tapped}")[1]["status"] == "CAPTURED", "the tap is captured")
    status, online, _ = merchant("POST", "/v1/payments",
                                 {"amount": {"amountMinor": 3_000, "currency": "EUR"},
                                  "card": customer.card, "entryMode": "CONTACTLESS"}, str(uuid.uuid4()))
    expect(status == 201 and online["status"] == "AUTHORIZED", "a €30.00 payment is authorized", online)
    status, captured, _ = merchant("POST", f"/v1/payments/{online['id']}/capture",
                                   {"amount": {"amountMinor": 2_500, "currency": "EUR"}}, str(uuid.uuid4()))
    expect(status == 200 and captured["capturedAmount"]["amountMinor"] == 2_500, "€25.00 of it is captured", captured)
    expect(customer.balance() == 10_000 - 6_000 - 3_000, "both are held in full at Cais")

    print("2. Clearing: the processor presents them, Cais completes them")
    status, runs, _ = call("POST", f"{PROCESSOR}/admin/v1/clearing-runs", token=OPERATOR_KEY)
    expect(status == 200 and runs["data"] and runs["data"][-1]["status"] == "ANSWERED", "the clearing batch is answered", runs)
    for pid in (tapped, online["id"]):
        clearing = merchant("GET", f"/v1/payments/{pid}")[1].get("clearing", {})
        expect(clearing.get("status") == "ACCEPTED", f"the network accepts {pid}", clearing)
    completed = eventually(
        lambda: sum(t["cardPayment"]["status"] == "COMPLETED" for t in customer.card_payments()) >= 2, 30, 0.5)
    expect(completed, "the app shows both payments Completed")
    expect(customer.balance() == 10_000 - 6_000 - 2_500, "the €5.00 not captured is given back")

    print("3. Clearing again presents nothing twice")
    status, again, _ = call("POST", f"{PROCESSOR}/admin/v1/clearing-runs", token=OPERATOR_KEY)
    expect(status == 200 and again["data"] == [], "nothing left to clear", again)
    expect(customer.balance() == 10_000 - 6_000 - 2_500, "the balance doesn't move")

    print("4. Settlement: the network closes a cycle")
    status, cycle, _ = call("POST", f"{NETWORK}/v1/settlement-cycles", token=OPERATOR_KEY, key=str(uuid.uuid4()))
    expect(status == 201, "the operator closes the cycle", cycle)
    rates = cycle["rates"]
    issuer = next(p for p in cycle["positions"] if p["role"] == "ISSUER" and p["member"] == "cais")
    acquirer = next(p for p in cycle["positions"] if p["role"] == "ACQUIRER")
    gross = issuer["gross"]["amountMinor"]
    interchange = issuer["interchange"]["amountMinor"]
    expect(acquirer["gross"]["amountMinor"] == gross and acquirer["interchange"]["amountMinor"] == interchange,
           "issuer and acquirer settle the same gross and interchange (one acquirer in the demo)")
    pays = issuer["net"]["amountMinor"]
    receives = acquirer["net"]["amountMinor"]
    kept = sum(m["amountMinor"] for m in cycle["networkFees"])
    expect(pays == gross - interchange + issuer["schemeFees"]["amountMinor"], "Cais pays gross − interchange + its fees")
    expect(receives == gross - interchange - acquirer["schemeFees"]["amountMinor"],
           "the processor receives gross − interchange − its fees")
    expect(kept > 0, f"the network keeps fees ({kept}): €60.00 pays the issuer fee, €25.00 and up the acquirer's")
    expect(pays == receives + kept, f"what Cais pays ({pays}) = what the processor receives ({receives}) + the network's fees ({kept})")

    print("5. Both members book and reconcile the report")
    booked = eventually(
        lambda: call("POST", f"{PROCESSOR}/admin/v1/settlement-polls", token=OPERATOR_KEY)[1]["data"], 30, 1)
    report = next((b for b in booked or [] if b["reportId"] == acquirer["reportId"]), None)
    expect(report is not None and report["reconciliation"] == "MATCHED", "the processor's reconciliation matches", booked)
    reconciled = eventually(lambda: neobank_sql(
        f"SELECT reconciliation FROM settlement_reports WHERE report_id = '{issuer['reportId']}'"), 30, 1)
    expect(reconciled == "MATCHED", "Cais's reconciliation matches", reconciled)
    for pid in (tapped, online["id"]):
        expect(merchant("GET", f"/v1/payments/{pid}")[1]["status"] == "SETTLED", f"{pid} is settled")

    print("6. The merchant is paid out, net of the processor's charge")
    payouts = merchant("GET", "/v1/payouts")[1]["data"]
    payout = next((p for p in payouts if p["settlementReportId"] == acquirer["reportId"]), None)
    expect(payout is not None and payout["status"] == "PAID", "a payout for the report", payouts)
    detail = merchant("GET", f"/v1/payouts/{payout['id']}")[1]
    lines = {line["paymentId"]: line for line in detail["payments"]}
    for pid, amount in ((tapped, 6_000), (online["id"], 2_500)):
        line = lines.get(pid)
        expect(line is not None and line["amount"]["amountMinor"] == amount
               and line["fee"]["amountMinor"] == fee(amount, 140), f"{pid}: {amount} settled, 1.40% charged", line)
    expect(payout["amount"]["amountMinor"] == sum(l["net"]["amountMinor"] for l in detail["payments"]),
           "the payout is the sum of its payments' net amounts")
    expect(rates["interchangeBps"] == 20, "interchange at 20 bps, as configured")

    print("7. The merchant dashboard serves the same payouts")
    with urllib.request.urlopen(f"{DASHBOARD}/", timeout=30) as response:
        expect(response.status == 200 and "Mooring dashboard" in response.read().decode(), "the dashboard page is served")
    status, through, _ = call("GET", f"{DASHBOARD}/v1/payouts", token=MERCHANT_KEY)
    expect(status == 200 and any(p["id"] == payout["id"] for p in through["data"]),
           "the dashboard reaches the merchant API, and sees the payout")

    print("M2 checklist passed")


if __name__ == "__main__":
    main()
