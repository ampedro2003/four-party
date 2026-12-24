#!/usr/bin/env python3
"""The system simulator (PL3 design; ADR 0035): breaks the links between the products on purpose,
then checks that money still adds up across all of them.

Each scenario sets fault rules on the proxy (tools/simulator/faults.py), takes payments the way a
merchant and a customer would, heals the links, and checks what that scenario promises. At the end
everything is cleared and settled, and the global invariants are checked across the three products:
every ledger balances, no customer has a hold left that nobody will release, every captured payment
cleared exactly once at the network and at the issuer, each customer's balance is exactly what the
processor charged them, both members reconcile every report, and the network's positions add up.

    docker compose -p four-party-demo -f platform/compose/compose.yaml -f platform/compose/simulator.yaml \\
      --profile demo up -d --build --wait
    python tools/simulator/simulate.py [scenario ...]

Env: FAULTS_URL (default http://localhost:9090), COMPOSE_PROJECT, and the URLs of the demo checks.
Reads the databases (never writes) through `docker compose exec psql`, as m2_check.py does, because
no product has a back-office API for these totals yet. Standard library only. Exits non-zero on the
first broken promise.
"""

import json
import os
import random
import subprocess
import sys
import threading
import time
import urllib.request
import uuid

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "demo"))

from m1_check import Customer, call, eventually, expect  # noqa: E402
from m2_check import NETWORK, OPERATOR_KEY, PROCESSOR, PROJECT, merchant  # noqa: E402
from m3_check import payment_uuid  # noqa: E402  (decodes any prefixed public id)

FAULTS = os.environ.get("FAULTS_URL", "http://localhost:9090")
COMPOSE = ["docker", "compose", "-p", PROJECT, "-f", "platform/compose/compose.yaml",
           "-f", "platform/compose/simulator.yaml"]
ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..")
CAIS_THROUGH_FAULTS = "http://faults:9090/neobank/network"


# --- The links, the products, the databases.

def faults(*rules):
    """Replaces the proxy's rules (none: heal)."""
    data = json.dumps(list(rules)).encode()
    request = urllib.request.Request(f"{FAULTS}/_faults/rules", data=data, method="PUT",
                                     headers={"Content-Type": "application/json"})
    urllib.request.urlopen(request, timeout=10).read()


def sql(product, query):
    out = subprocess.run(COMPOSE + ["exec", "-T", f"{product}-db", "psql", "-U", product, "-d", product, "-tAc", query],
                         capture_output=True, text=True, cwd=ROOT)
    if out.returncode != 0:
        raise RuntimeError(f"{product}: {out.stderr.strip()} in: {query}")
    return out.stdout.strip()


def number(product, query):
    return int(sql(product, query) or 0)


def compose(*args):
    subprocess.run(COMPOSE + list(args), check=True, cwd=ROOT, capture_output=True)


class Run:
    """What this run did, so the invariants look only at it (the demo stack keeps older data)."""

    def __init__(self):
        self.started = sql("processor", "SELECT now()")
        self.customers = []
        self.captured = {}  # customer index → captured minor units

    def customer(self):
        c = Customer()
        self.customers.append(c)
        self.captured[len(self.customers) - 1] = 0
        return len(self.customers) - 1, c


def authorize(customer, amount, expect_status=None):
    status, payment, _ = merchant("POST", "/v1/payments", {
        "amount": {"amountMinor": amount, "currency": "EUR"}, "card": customer.card,
        "entryMode": "CONTACTLESS"}, str(uuid.uuid4()))
    expect(status == 201, f"the processor answers a €{amount / 100:.2f} payment", payment)
    if expect_status:
        expect(payment["status"] == expect_status, f"it is {expect_status}", payment)
    return payment


def capture(run, index, payment):
    status, captured, _ = merchant("POST", f"/v1/payments/{payment['id']}/capture", None, str(uuid.uuid4()))
    expect(status == 200 and captured["status"] == "CAPTURED", "it is captured", captured)
    run.captured[index] += captured["capturedAmount"]["amountMinor"]


def cancel(payment):
    status, cancelled, _ = merchant("POST", f"/v1/payments/{payment['id']}/cancel", None, str(uuid.uuid4()))
    expect(status == 200 and cancelled["status"] == "CANCELLED", "it is cancelled", cancelled)


def clearing_run():
    status, runs, _ = call("POST", f"{PROCESSOR}/admin/v1/clearing-runs", token=OPERATOR_KEY)
    expect(status == 200, "the operator runs clearing", runs)
    return runs["data"]


def issuer_message(record):
    """Cais knows a payment by the network's authorization id (`nw-…`), not the processor's."""
    return "nw-" + sql("network", f"SELECT id FROM authorizations WHERE acquirer_message_id = '{record}'")


def steady(read, attempts=5):
    """A read through Docker's port forwarding can drop just after a container restarts: try again."""
    for attempt in range(attempts):
        try:
            return read()
        except OSError:
            if attempt == attempts - 1:
                raise
            time.sleep(2)


def up(url):
    try:
        with urllib.request.urlopen(url, timeout=5) as response:
            return response.status == 200
    except OSError:
        return False


def back_to(customer, balance, seconds=45):
    return eventually(lambda: customer.balance() == balance, seconds, 0.5)


# --- Scenarios. Each one leaves the links healed.

def lost_authorization_reply(run):
    """The network approves, but its answer never reaches the processor, not even on the resend."""
    _, c = run.customer()
    start = c.balance()
    # Two: the processor sends again once when a connection fails (rolling deploys, ADR 0038).
    faults({"route": "network", "method": "POST", "path": "/acquirer/v1/authorizations",
            "action": "drop_reply", "times": 2})
    payment = authorize(c, 1_200)
    faults()
    expect(payment["status"] == "FAILED", "the processor reports the payment failed", payment)
    expect(back_to(c, start), "the processor's reversal releases the hold at Cais")


def authorization_reply_lost_once(run):
    """One answer is lost: the processor's resend gets the same approval, and the card is held once."""
    _, c = run.customer()
    start = c.balance()
    faults({"route": "network", "method": "POST", "path": "/acquirer/v1/authorizations",
            "action": "drop_reply", "times": 1})
    payment = authorize(c, 1_300, "AUTHORIZED")
    faults()
    expect(back_to(c, start - 1_300), "the resend holds the money once")
    cancel(payment)
    expect(back_to(c, start), "cancelling releases the hold")


def issuer_down(run):
    """Cais answers 503: the network declines on its behalf (no stand-in, ADR 0023)."""
    _, c = run.customer()
    start = c.balance()
    faults({"route": "neobank", "method": "POST", "path": "/network/v1/authorizations", "action": "error", "times": 1})
    payment = authorize(c, 900)
    faults()
    expect(payment["status"] == "DECLINED" and payment.get("declineReason") == "ISSUER_UNAVAILABLE",
           "the payment is declined, issuer unavailable", payment)
    expect(c.balance() == start, "nothing is held")


def lost_issuer_reply(run):
    """Cais approves and holds, but its answer is lost: the network declines and reverses the hold."""
    _, c = run.customer()
    start = c.balance()
    faults({"route": "neobank", "method": "POST", "path": "/network/v1/authorizations",
            "action": "drop_reply", "times": 1})
    payment = authorize(c, 1_500)
    faults()
    expect(payment["status"] in ("DECLINED", "FAILED"), "the payment does not go through", payment)
    expect(back_to(c, start), "the network's reversal releases Cais's hold")


def slow_issuer(run):
    """Cais answers after the network's 3 s timeout."""
    _, c = run.customer()
    start = c.balance()
    faults({"route": "neobank", "method": "POST", "path": "/network/v1/authorizations",
            "action": "delay", "ms": 4_000, "times": 1})
    payment = authorize(c, 700)
    faults()
    expect(payment["status"] in ("DECLINED", "FAILED"), "the payment times out", payment)
    expect(back_to(c, start), "the late hold is reversed")


def duplicated_messages(run):
    """Every authorization is sent twice on both links: one hold, one payment."""
    index, c = run.customer()
    start = c.balance()
    faults({"route": "network", "method": "POST", "path": "/acquirer/v1/authorizations", "action": "duplicate", "times": 1},
           {"route": "neobank", "method": "POST", "path": "/network/v1/authorizations", "action": "duplicate", "times": 1})
    payment = authorize(c, 2_000, "AUTHORIZED")
    faults()
    expect(c.balance() == start - 2_000, "Cais holds the amount once")
    capture(run, index, payment)
    second = authorize(c, 300, "AUTHORIZED")
    faults({"route": "network", "method": "POST", "path": "/acquirer/v1/reversals", "action": "duplicate", "times": 1},
           {"route": "neobank", "method": "POST", "path": "/network/v1/reversals", "action": "duplicate", "times": 1})
    cancel(second)
    expect(back_to(c, start - 2_000), "a doubled reversal releases the hold once")
    faults()


def lost_clearing_answer(run):
    """The network takes a clearing batch, but its answer is lost: the processor sends it again."""
    index, c = run.customer()
    payment = authorize(c, 1_100, "AUTHORIZED")
    capture(run, index, payment)
    faults({"route": "network", "method": "POST", "path": "/acquirer/v1/clearing-batches",
            "action": "drop_reply", "times": 2})
    first = clearing_run()
    faults()
    expect(first and first[-1]["status"] == "SUBMITTED", "the run stays open without an answer", first)
    again = clearing_run()
    expect(again and again[0]["batchId"] == first[-1]["batchId"] and again[0]["status"] == "ANSWERED",
           "the same batch is sent again and answered", again)
    record = f"pay-{payment_uuid(payment['id'])}"
    expect(number("network", f"SELECT count(*) FROM clearing_records WHERE acquirer_record_id = '{record}'") == 1,
           "the network cleared it once")


def issuer_clearing_outage(run):
    """Cais refuses clearing deliveries for a while, then gets each one twice."""
    index, c = run.customer()
    payment = authorize(c, 1_600, "AUTHORIZED")
    capture(run, index, payment)
    faults({"route": "neobank", "method": "POST", "path": "/network/v1/clearing-batches", "action": "error", "times": 2},
           {"route": "neobank", "method": "POST", "path": "/network/v1/clearing-batches", "action": "duplicate"})
    clearing_run()
    original = issuer_message(f"pay-{payment_uuid(payment['id'])}")
    applied = eventually(lambda: number(
        "neobank", f"SELECT count(*) FROM card_clearings WHERE original_message_id = '{original}'") >= 1, 45, 1)
    faults()
    expect(applied, "the network's outbox retries until Cais takes the clearing")
    expect(eventually(lambda: any(t["cardPayment"]["status"] == "COMPLETED" for t in c.card_payments()), 30, 0.5),
           "the app shows the payment Completed")


def dead_issuer(run):
    """Cais is stopped: payments are declined, and nothing is lost once it is back."""
    index, c = run.customer()
    start = c.balance()
    held = authorize(c, 800, "AUTHORIZED")
    capture(run, index, held)
    compose("stop", "neobank")
    try:
        payment = authorize(c, 500)
        expect(payment["status"] == "DECLINED", "a payment while Cais is down is declined", payment)
        clearing_run()  # the network accepts; its delivery to Cais waits
    finally:
        compose("start", "neobank")
    expect(eventually(lambda: up(f"{os.environ.get('NEOBANK_URL', 'http://localhost:8080')}/actuator/health"), 120, 2),
           "Cais is back")
    expect(eventually(lambda: any(t["cardPayment"]["status"] == "COMPLETED" for t in steady(c.card_payments)), 90, 1),
           "the clearing sent while it was down arrives")
    expect(steady(c.balance) == start - 800, "only the captured payment is charged")


def stand_in(run):
    """Cais can't be reached but asked for stand-in: the network approves within Cais's limits, and Cais
    holds the money when the advice reaches it (ADR 0045)."""
    index, c = run.customer()
    start = c.balance()
    capture(run, index, authorize(c, 500, "AUTHORIZED"))  # Cais approves this card itself first
    status, limits, _ = call("PUT", f"{NETWORK}/v1/members/cais/stand-in",
                             {"currency": "EUR", "maxAmountMinor": 2_000, "dailyAmountMinor": 3_000,
                              "cardNotPresent": False}, OPERATOR_KEY)
    expect(status == 200, "the operator sets Cais's stand-in limits", limits)
    try:
        faults({"route": "neobank", "method": "POST", "path": "/network/", "action": "error"})
        stood_in = authorize(c, 1_500, "AUTHORIZED")
        over = authorize(c, 2_500)
        expect(over["status"] == "DECLINED" and over.get("declineReason") == "ISSUER_UNAVAILABLE",
               "a payment over the per-payment limit is declined", over)
        cancelled = authorize(c, 1_500, "AUTHORIZED")
        past_daily = authorize(c, 100)
        expect(past_daily["status"] == "DECLINED", "past the daily limit, the network stops standing in", past_daily)
        capture(run, index, stood_in)
        cancel(cancelled)
        expect(steady(c.balance) == start - 500, "Cais holds nothing for them yet: it hasn't heard")
    finally:
        faults()
        call("DELETE", f"{NETWORK}/v1/members/cais/stand-in", None, OPERATOR_KEY)
    expect(back_to(c, start - 2_000, 60),
           "the advices reach Cais: the captured payment is held, the cancelled one released")
    expect(number("neobank", f"""
        SELECT count(*) FROM card_authorizations WHERE message_id = '{issuer_message('pay-' + payment_uuid(stood_in['id']))}'
          AND stand_in AND status = 'APPROVED'""") == 1, "Cais marks the payment as approved by the network")


def storm(run):
    """Four customers pay at once while a fifth of the messages on every link are lost or doubled."""
    customers = [run.customer() for _ in range(4)]
    starts = {i: c.balance() for i, c in customers}
    rules = []
    for route, prefix in (("network", "/acquirer/v1/"), ("neobank", "/network/v1/")):
        for path in ("authorizations", "reversals"):
            rules.append({"route": route, "method": "POST", "path": prefix + path, "action": "drop_reply", "p": 0.1})
            rules.append({"route": route, "method": "POST", "path": prefix + path, "action": "duplicate", "p": 0.1})
    faults(*rules)
    lock = threading.Lock()
    outcomes = []

    def shop(index, customer, seed):
        rnd = random.Random(seed)
        for _ in range(5):
            payment = authorize(customer, rnd.choice((150, 420, 999, 1_250)))
            if payment["status"] != "AUTHORIZED":
                with lock:
                    outcomes.append(payment["status"])
                continue
            if rnd.random() < 0.7:
                capture(run, index, payment)  # each thread owns its own index in run.captured
                with lock:
                    outcomes.append("CAPTURED")
            else:
                cancel(payment)
                with lock:
                    outcomes.append("CANCELLED")

    threads = [threading.Thread(target=shop, args=(i, c, n)) for n, (i, c) in enumerate(customers)]
    for t in threads:
        t.start()
    for t in threads:
        t.join()
    faults()
    print(f"  ..    outcomes: { {o: outcomes.count(o) for o in sorted(set(outcomes))} }")
    expect(len(outcomes) == 20, "every payment got an answer", outcomes)
    for i, c in customers:
        expect(back_to(c, starts[i] - run.captured[i], 60),
               f"customer {i}: only captured payments stay held once the reversals are through")


SCENARIOS = [lost_authorization_reply, authorization_reply_lost_once, issuer_down, lost_issuer_reply, slow_issuer, duplicated_messages,
             lost_clearing_answer, issuer_clearing_outage, dead_issuer, stand_in, storm]


# --- Settle everything, then check the whole system.

def settle_all():
    # One clearing call sends one batch of at most 500 (PR5): call until nothing is left to clear.
    for _ in range(100):
        runs = clearing_run()
        if not runs:
            break
    status, cycle, _ = call("POST", f"{NETWORK}/v1/settlement-cycles", token=OPERATOR_KEY, key=str(uuid.uuid4()))
    expect(status == 201, "the operator closes a settlement cycle", cycle)
    acquirer = next((p for p in cycle["positions"] if p["role"] == "ACQUIRER"), None)
    issuer = next((p for p in cycle["positions"] if p["role"] == "ISSUER" and p["member"] == "cais"), None)
    if acquirer:
        expect(eventually(lambda: any(b["reportId"] == acquirer["reportId"] for b in call(
            "POST", f"{PROCESSOR}/admin/v1/settlement-polls", token=OPERATOR_KEY)[1]["data"])
            or number("processor", f"SELECT count(*) FROM settlement_reports WHERE report_id = '{acquirer['reportId']}'") == 1,
            30, 1), "the processor books the report")
    if issuer:
        expect(eventually(lambda: number(
            "neobank", f"SELECT count(*) FROM settlement_reports WHERE report_id = '{issuer['reportId']}'") == 1, 30, 1),
            "Cais books the report")


def invariants(run):
    since = run.started
    print("Invariants across the products")
    for product in ("neobank", "processor"):
        expect(number(product, "SELECT coalesce(sum(amount_minor), 0) FROM ledger_entries") == 0,
               f"{product}: every ledger transaction balances")
    for i, c in enumerate(run.customers):
        open_holds = number("neobank", f"""
            SELECT count(*) FROM card_authorizations
            WHERE account_id = '{payment_uuid(c.account)}' AND status = 'APPROVED'""")
        expect(open_holds == 0, f"customer {i}: no hold is left open")
        expect(steady(c.balance) == 10_000 - run.captured[i],
               f"customer {i}: the balance is €100.00 less exactly what was captured ({run.captured[i]})")
    captured = sql("processor", f"""
        SELECT string_agg('pay-' || id, ',') FROM payments
        WHERE created_at >= '{since}' AND status IN ('CAPTURED', 'SETTLED')""").split(",")
    for record in [r for r in captured if r]:
        expect(number("network", f"SELECT count(*) FROM clearing_records WHERE acquirer_record_id = '{record}' AND type = 'SALE'") == 1,
               f"{record} cleared once at the network")
        expect(number("neobank", f"SELECT count(*) FROM card_clearings WHERE original_message_id = '{issuer_message(record)}' AND type = 'SALE'") == 1,
               f"{record} cleared once at Cais")
        expect(sql("processor", f"SELECT status FROM payments WHERE 'pay-' || id = '{record}'") == "SETTLED",
               f"{record} is settled")
    expect(number("processor", f"SELECT count(*) FROM settlement_reports WHERE received_at >= '{since}' AND reconciliation <> 'MATCHED'") == 0,
           "the processor reconciles every report")
    expect(number("neobank", f"SELECT count(*) FROM settlement_reports WHERE received_at >= '{since}' AND reconciliation <> 'MATCHED'") == 0,
           "Cais reconciles every report")
    unbalanced = sql("network", f"""
        SELECT string_agg(c.id::text, ',') FROM settlement_cycles c
        WHERE c.closed_at >= '{since}' AND
          -- Positions are signed from the network's side: an issuer's is negative (it pays).
          (SELECT coalesce(sum(net_minor), 0) FROM settlement_positions p WHERE p.cycle_id = c.id)
          + (SELECT coalesce(sum(r.issuer_fee_minor + r.acquirer_fee_minor), 0)
              FROM clearing_records r WHERE r.cycle_id = c.id) <> 0""")
    expect(not unbalanced, "the network: what issuers pay = what acquirers receive + the network's fees", unbalanced)


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    os.chdir(ROOT)
    chosen = [s for s in SCENARIOS if len(sys.argv) < 2 or s.__name__ in sys.argv[1:]]
    expect(chosen, "known scenarios", [s.__name__ for s in SCENARIOS])
    # Route the network's calls to Cais through the proxy (an existing registration keeps its URL).
    status, member, _ = call("PUT", f"{NETWORK}/v1/members/cais",
                             {"name": "Cais", "role": "ISSUER", "endpoint": CAIS_THROUGH_FAULTS}, OPERATOR_KEY)
    expect(status in (200, 201) and member["endpoint"] == CAIS_THROUGH_FAULTS, "Cais is reached through the proxy", member)
    faults()
    run = Run()
    try:
        for i, scenario in enumerate(chosen, 1):
            print(f"{i}. {scenario.__name__}: {scenario.__doc__.strip()}")
            scenario(run)
    finally:
        faults()
    print("Settling everything")
    settle_all()
    invariants(run)
    print(f"Simulator passed: {len(chosen)} scenarios, invariants hold")


if __name__ == "__main__":
    t0 = time.monotonic()
    main()
    print(f"({time.monotonic() - t0:.0f} s)")
