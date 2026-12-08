#!/usr/bin/env python3
"""The M6 "disputes" checklist (docs/milestones/M6-disputes.md), run against the Compose demo after
the earlier milestones' checks.

A Cais customer pays €20.00 at the till; it clears, settles and the merchant is paid. The customer
disputes it in Cais: the network opens it, Cais gives the money back, and the merchant sees it,
unrefundable. Settlement takes it from the merchant. The merchant represents with evidence: Cais takes
the money again and settlement returns it to the merchant. The customer escalates; the network's
operator rules for the customer: Cais gives it back for good, the merchant loses, and settlement takes
it from the merchant again. Every report matches on both sides.

    docker compose -p four-party-demo -f platform/compose/compose.yaml --profile demo up -d --build
    python tools/demo/m6_check.py

Env: the variables of m2_check.py. Standard library only. Exits non-zero on the first failed check.
"""

import sys
import uuid

from m1_check import NEOBANK, Customer, call, eventually, expect, open_session, pay
from m2_check import DASHBOARD, MERCHANT_KEY, NETWORK, OPERATOR_KEY, fee, merchant
from m3_check import clear, payout_for, settle


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    customer = Customer()

    print("1. A €20.00 tap clears and settles; the merchant is paid")
    session = open_session(2_000)
    status, paid, _ = pay(session, customer.card, "m6-tap")
    expect(status == 201 and paid["status"] == "COMPLETED", "the terminal shows Approved", paid)
    sale = paid["payment"]["id"]
    clear()
    first = payout_for(settle())
    expect(first is not None and first["amount"]["amountMinor"] == 2_000 - fee(2_000, 140), "a payout of €19.72", first)
    collected = eventually(lambda: next((t for t in customer.card_payments()
                                         if t["type"] == "CARD_PAYMENT" and t["cardPayment"]["status"] == "COMPLETED"), None), 30, 0.5)
    expect(collected, "Cais shows the payment completed")
    after_sale = customer.balance()

    print("2. The customer disputes it in Cais; the network opens it and the money is back")
    key = str(uuid.uuid4())
    body = {"transactionId": collected["id"], "reasonCode": "NOT_RECEIVED", "note": "Never arrived"}
    status, dispute, _ = call("POST", f"{NEOBANK}/v1/disputes", body, customer.token, key)
    expect(status == 202 and dispute["status"] == "SUBMITTING", "the dispute is accepted for filing", dispute)
    status, again, _ = call("POST", f"{NEOBANK}/v1/disputes", body, customer.token, key)
    expect(again["id"] == dispute["id"], "a retry files nothing more", again)
    opened = eventually(lambda: cais_dispute(customer, dispute["id"])["status"] == "OPEN", 30, 0.5)
    expect(opened, "the network opens it")
    expect(eventually(lambda: customer.balance() == after_sale + 2_000, 10, 0.5), "€20.00 is back in Cais")
    rows = customer.card_payments()
    expect(any(r.get("cardPayment", {}).get("dispute", {}).get("id") == dispute["id"] for r in rows),
           "the payment's row shows the dispute", rows[:3])

    print("3. The merchant sees it, and the payment can't be refunded")
    mine = eventually(lambda: next((d for d in merchant("GET", "/v1/disputes")[1]["data"] if d["paymentId"] == sale), None), 30, 1)
    expect(mine and mine["status"] == "OPEN" and mine["respondBy"], "the dashboard lists it, with a deadline", mine)
    expect(merchant("GET", f"/v1/payments/{sale}")[1]["disputedAmount"]["amountMinor"] == 2_000, "€20.00 is held by it")
    status, problem, _ = merchant("POST", f"/v1/payments/{sale}/refunds", None, str(uuid.uuid4()))
    expect(status == 422 and problem["code"] == "REFUND_EXCEEDS_CAPTURE", "a refund is refused", problem)

    print("4. Settlement takes the chargeback from the merchant")
    chargeback = settle()
    expect(payout_for(chargeback) is None, "the merchant is paid nothing: it owes the chargeback")

    print("5. The merchant represents with evidence; Cais takes the money again")
    evidence = {"evidence": "Signed delivery note, 3 Dec"}
    status, represented, _ = call("POST", f"{DASHBOARD}/v1/disputes/{mine['id']}/representment", evidence,
                                  MERCHANT_KEY, str(uuid.uuid4()))
    expect(status == 200 and represented["status"] == "REPRESENTED", "the dispute is represented", represented)
    seen = eventually(lambda: cais_dispute(customer, dispute["id"])["status"] == "REPRESENTED", 60, 0.5)
    expect(seen, "Cais hears of it")
    shown = cais_dispute(customer, dispute["id"])
    expect(shown.get("merchantEvidence") == evidence["evidence"] and shown.get("respondBy"),
           "the customer sees the evidence and their deadline", shown)
    expect(customer.balance() == after_sale, "the €20.00 is taken back")
    representment = settle()
    expect(payout_for(representment) is None, "the representment settles: the merchant is even, so no payout")

    print("6. The customer escalates; the operator rules for the customer")
    status, escalated, _ = call("POST", f"{NEOBANK}/v1/disputes/{dispute['id']}/escalation", None,
                                customer.token, str(uuid.uuid4()))
    expect(status == 200 and escalated["status"] == "ARBITRATION", "the dispute goes to arbitration", escalated)
    at_network = next((d for d in call("GET", f"{NETWORK}/v1/disputes?status=ARBITRATION", token=OPERATOR_KEY)[1]["data"]
                       if d.get("issuerDisputeId") == dispute["id"]), None)
    expect(at_network is not None, "the operator sees it in arbitration")
    status, ruled, _ = call("POST", f"{NETWORK}/v1/disputes/{at_network['id']}/ruling", {"outcome": "ISSUER_WON"},
                            OPERATOR_KEY, str(uuid.uuid4()))
    expect(status == 200 and ruled["status"] == "CLOSED", "the operator rules", ruled)
    won = eventually(lambda: cais_dispute(customer, dispute["id"]).get("outcome") == "WON", 60, 0.5)
    expect(won, "Cais shows the dispute won")
    expect(customer.balance() == after_sale + 2_000, "the €20.00 is back for good")
    lost = eventually(lambda: merchant("GET", f"/v1/disputes/{mine['id']}")[1].get("outcome") == "LOST", 30, 1)
    expect(lost, "the merchant sees it lost")
    expect("disputedAmount" in merchant("GET", f"/v1/payments/{sale}")[1], "the payment stays held: the merchant lost")

    print("7. Settlement takes it from the merchant again; the next sale nets it")
    arbitration = settle()
    expect(payout_for(arbitration) is None, "no payout while the merchant owes")
    session = open_session(5_000)
    status, paid, _ = pay(session, customer.card, "m6-tap-2")
    expect(status == 201, "another €50.00 tap", paid)
    clear()
    netted = payout_for(settle())
    expect(netted is not None and netted["amount"]["amountMinor"] == 5_000 - fee(5_000, 140) - 2_000,
           "the payout is €49.30 less the €20.00 lost", netted)
    print("M6 checklist passed")


def cais_dispute(customer, dispute_id):
    return call("GET", f"{NEOBANK}/v1/disputes/{dispute_id}", token=customer.token)[1]


if __name__ == "__main__":
    main()
