#!/usr/bin/env python3
"""The M3 "merchant-ready" checklist (docs/milestones/M3-merchant-ready.md), run against the Compose
demo after M1's and M2's.

The merchant registers a webhook endpoint served by this script. A Cais customer pays €20.00 at the
till; it clears and settles. The merchant refunds €5.00 from the dashboard; the refund clears, Cais
shows the money back, and settlement nets it: the next payout is €5.00 smaller. Every event reaches
the endpoint signed, and a delivery the endpoint fails is sent again. As in m2_check.py, the neobank's
reconciliation is read from its database (it has no back-office API yet).

    docker compose -p four-party-demo -f platform/compose/compose.yaml --profile demo up -d --build
    python tools/demo/m3_check.py

The processor reaches this script at host.docker.internal (Compose maps it on Linux too).
Env: WEBHOOK_PORT (default 9919), WEBHOOK_HOST (default host.docker.internal), and the variables of
m2_check.py. Standard library only. Exits non-zero on the first failed check.
"""

import hashlib
import hmac
import json
import os
import sys
import threading
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from m1_check import Customer, call, eventually, expect, open_session, pay
from m2_check import DASHBOARD, MERCHANT_KEY, NETWORK, OPERATOR_KEY, PROCESSOR, fee, merchant, neobank_sql

PORT = int(os.environ.get("WEBHOOK_PORT", "9919"))
HOOK_HOST = os.environ.get("WEBHOOK_HOST", "host.docker.internal")
ACQUIRER_KEY = "dev-acquirer-key-change-me"
PATH = "/m3-check"


class Receiver(BaseHTTPRequestHandler):
    """The merchant's webhook endpoint: records every delivery; fails the next `failures` of them."""

    deliveries = []
    failures = 0
    lock = threading.Lock()

    def do_POST(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", 0))).decode()
        with Receiver.lock:
            failing = Receiver.failures > 0
            if failing:
                Receiver.failures -= 1
            Receiver.deliveries.append({"headers": dict(self.headers), "body": body, "answered": 503 if failing else 200})
        self.send_response(503 if failing else 200)
        self.end_headers()

    def log_message(self, *args):
        pass


def events_of(event_type):
    return [d for d in Receiver.deliveries if d["headers"].get("Mooring-Event-Type") == event_type]


def object_ids(event_type):
    return {json.loads(d["body"])["data"]["object"]["id"] for d in events_of(event_type) if d["answered"] == 200}


def signed(delivery, secret):
    """What a merchant does: recompute HMAC-SHA256 of "t.body" and compare in constant time."""
    parts = dict(p.split("=", 1) for p in delivery["headers"]["Mooring-Signature"].split(","))
    expected = hmac.new(secret.encode(), f"{parts['t']}.{delivery['body']}".encode(), hashlib.sha256).hexdigest()
    return hmac.compare_digest(expected, parts["v1"]) and abs(time.time() - int(parts["t"])) < 300


def clear():
    status, runs, _ = call("POST", f"{PROCESSOR}/admin/v1/clearing-runs", token=OPERATOR_KEY)
    expect(status == 200 and runs["data"] and runs["data"][-1]["status"] == "ANSWERED", "the clearing batch is answered", runs)


def settle():
    """The network closes a cycle; both members book it. Returns the acquirer's report id."""
    status, cycle, _ = call("POST", f"{NETWORK}/v1/settlement-cycles", token=OPERATOR_KEY, key=str(uuid.uuid4()))
    expect(status == 201, "the operator closes a cycle", cycle)
    acquirer = next(p for p in cycle["positions"] if p["role"] == "ACQUIRER")
    issuer = next(p for p in cycle["positions"] if p["role"] == "ISSUER" and p["member"] == "cais")
    booked = eventually(lambda: [b for b in call("POST", f"{PROCESSOR}/admin/v1/settlement-polls", token=OPERATOR_KEY)[1]["data"]
                                 if b["reportId"] == acquirer["reportId"]], 30, 1)
    expect(booked and booked[0]["reconciliation"] == "MATCHED", "the processor books and matches the report", booked)
    reconciled = eventually(lambda: neobank_sql(
        f"SELECT reconciliation FROM settlement_reports WHERE report_id = '{issuer['reportId']}'"), 30, 1)
    expect(reconciled == "MATCHED", "Cais books and matches its report", reconciled)
    return acquirer["reportId"]


def payout_for(report_id):
    return next((p for p in merchant("GET", "/v1/payouts")[1]["data"] if p["settlementReportId"] == report_id), None)


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    server = ThreadingHTTPServer(("0.0.0.0", PORT), Receiver)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    url = f"http://{HOOK_HOST}:{PORT}{PATH}"

    print("1. The merchant registers a webhook endpoint")
    for endpoint in merchant("GET", "/v1/webhook-endpoints")[1]["data"]:
        if PATH in endpoint["url"]:  # left by an earlier run
            merchant("DELETE", f"/v1/webhook-endpoints/{endpoint['id']}")
    status, endpoint, _ = merchant("POST", "/v1/webhook-endpoints", {"url": url}, str(uuid.uuid4()))
    expect(status == 201 and endpoint["secret"].startswith("whsec_"), "the endpoint is created with its secret", endpoint)
    secret = endpoint["secret"]
    try:
        run(secret)
    finally:
        merchant("DELETE", f"/v1/webhook-endpoints/{endpoint['id']}")
        server.shutdown()
    print("M3 checklist passed")


def run(secret):
    customer = Customer()

    print("2. A €20.00 tap clears and settles; the merchant is paid")
    session = open_session(2_000)
    status, paid, _ = pay(session, customer.card, "m3-tap")
    expect(status == 201 and paid["status"] == "COMPLETED", "the terminal shows Approved", paid)
    sale = paid["payment"]["id"]
    clear()
    first = payout_for(settle())
    expect(first is not None and first["amount"]["amountMinor"] == 2_000 - fee(2_000, 140), "a payout of €19.72", first)
    after_sale = customer.balance()

    print("3. Refunds beyond the capture, or of a payment never captured, are refused")
    status, problem, _ = merchant("POST", f"/v1/payments/{sale}/refunds",
                                  {"amount": {"amountMinor": 2_001, "currency": "EUR"}}, str(uuid.uuid4()))
    expect(status == 422 and problem["code"] == "REFUND_EXCEEDS_CAPTURE", "more than was captured is refused", problem)
    status, held, _ = merchant("POST", "/v1/payments", {"amount": {"amountMinor": 700, "currency": "EUR"},
                                                       "card": customer.card, "entryMode": "CONTACTLESS"}, str(uuid.uuid4()))
    expect(status == 201 and held["status"] == "AUTHORIZED", "a payment is authorized, not captured", held)
    status, problem, _ = merchant("POST", f"/v1/payments/{held['id']}/refunds", None, str(uuid.uuid4()))
    expect(status == 409 and problem["code"] == "PAYMENT_NOT_REFUNDABLE", "it can't be refunded", problem)
    merchant("POST", f"/v1/payments/{held['id']}/cancel", None, str(uuid.uuid4()))

    print("4. The network rejects a refund with no accepted sale, or beyond what was cleared")
    batch = {"batchId": f"m3-{uuid.uuid4()}", "records": [
        {"recordId": f"m3-{uuid.uuid4()}", "originalMessageId": f"pay-{uuid.uuid4()}", "type": "REFUND",
         "amount": {"amountMinor": 100, "currency": "EUR"}},
        {"recordId": f"m3-{uuid.uuid4()}", "originalMessageId": f"pay-{payment_uuid(sale)}", "type": "REFUND",
         "amount": {"amountMinor": 2_001, "currency": "EUR"}}]}
    status, answer, _ = call("POST", f"{NETWORK}/acquirer/v1/clearing-batches", batch, ACQUIRER_KEY)
    reasons = [r.get("reason") for r in (answer or {}).get("records", [])]
    expect(status == 200 and all(r["status"] == "REJECTED" for r in answer["records"])
           and reasons[1] == "REFUND_EXCEEDS_CLEARED", "both refunds are rejected", answer)

    print("5. The merchant refunds €5.00 from the dashboard")
    key = str(uuid.uuid4())
    body = {"amount": {"amountMinor": 500, "currency": "EUR"}}
    status, refund, _ = call("POST", f"{DASHBOARD}/v1/payments/{sale}/refunds", body, MERCHANT_KEY, key)
    expect(status == 201 and refund["status"] == "PENDING", "the refund is pending", refund)
    status, again, headers = call("POST", f"{DASHBOARD}/v1/payments/{sale}/refunds", body, MERCHANT_KEY, key)
    expect(again["id"] == refund["id"] and headers.get("Idempotent-Replayed") == "true", "a retry refunds nothing more")
    expect(merchant("GET", f"/v1/payments/{sale}")[1]["refundedAmount"]["amountMinor"] == 500, "the payment shows €5.00 refunded")

    print("6. The refund clears: Cais shows the money back")
    clear()
    back = eventually(lambda: customer.balance() == after_sale + 500, 30, 0.5)
    expect(back, "the customer's balance is €5.00 higher")
    rows = call("GET", f"{customer_url(customer)}/transactions", token=customer.token)[1]["data"]
    expect(any(r.get("cardPayment", {}).get("status") == "REFUNDED" for r in rows), "the app shows a Refunded row", rows[:3])

    print("7. Settlement nets the refund; the next payout is €5.00 smaller")
    refund_report = settle()
    expect(payout_for(refund_report) is None, "a report of only a refund pays the merchant nothing")
    expect(merchant("GET", f"/v1/refunds/{refund['id']}")[1]["status"] == "SUCCEEDED", "the refund succeeded")
    session = open_session(1_000)
    status, paid, _ = pay(session, customer.card, "m3-tap-2")
    expect(status == 201, "another €10.00 tap", paid)
    clear()
    second = payout_for(settle())
    expect(second is not None and second["amount"]["amountMinor"] == 1_000 - fee(1_000, 140) - 500
           and second["carriedOver"]["amountMinor"] == 500, "the payout is €9.86 less the €5.00 refunded", second)

    print("8. Every change reached the webhook endpoint, signed")
    wanted = {"payment.authorized": sale, "payment.captured": sale, "payment.settled": sale,
              "refund.created": refund["id"], "refund.succeeded": refund["id"], "payout.paid": second["id"]}
    arrived = eventually(lambda: all(oid in object_ids(t) for t, oid in wanted.items()), 30, 0.5)
    expect(arrived, "payment, refund and payout events arrived", sorted({d["headers"]["Mooring-Event-Type"] for d in Receiver.deliveries}))
    expect(all(signed(d, secret) for d in Receiver.deliveries), "every delivery's signature checks out")
    mismatched = [d["headers"]["Mooring-Event-Id"] for d in Receiver.deliveries if d["answered"] == 200
                  and merchant("GET", f"/v1/events/{d['headers']['Mooring-Event-Id']}")[1] != json.loads(d["body"])]
    expect(not mismatched, "the event log serves exactly what was delivered", mismatched)

    print("9. A delivery the endpoint fails is sent again")
    Receiver.failures = 1
    status, retried, _ = merchant("POST", "/v1/payments", {"amount": {"amountMinor": 300, "currency": "EUR"},
                                                          "card": customer.card, "entryMode": "CONTACTLESS"}, str(uuid.uuid4()))
    expect(status == 201, "one more payment", retried)
    def attempts_of_retried():
        found = [d for d in events_of("payment.authorized")
                 if json.loads(d["body"])["data"]["object"]["id"] == retried["id"]]
        return found if len(found) >= 2 else None

    attempts = eventually(attempts_of_retried, 40, 0.5)
    expect(attempts and attempts[0]["answered"] == 503 and attempts[-1]["answered"] == 200
           and attempts[0]["headers"]["Mooring-Event-Id"] == attempts[-1]["headers"]["Mooring-Event-Id"]
           and attempts[0]["body"] == attempts[-1]["body"], "the same event, failed once, is delivered on the retry", attempts)
    merchant("POST", f"/v1/payments/{retried['id']}/cancel", None, str(uuid.uuid4()))


def customer_url(customer):
    from m1_check import NEOBANK
    return f"{NEOBANK}/v1/accounts/{customer.account}"


def payment_uuid(payment_id):
    """pay_<Crockford base32 of the UUID> back to the UUID the network knows (pay-<uuid>)."""
    alphabet = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    value = 0
    for ch in payment_id.split("_", 1)[1]:
        value = value * 32 + alphabet.index(ch)
    return str(uuid.UUID(int=value))


if __name__ == "__main__":
    main()
