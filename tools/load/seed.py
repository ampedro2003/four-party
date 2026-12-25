"""Seeds the demo with funded customers and cards for the load tests (PL6), then snapshots the databases.

Every customer is made through the neobank's public API, as a real user would be: sign up, wait for
the mocked identity check, top up, get a card. BCrypt makes that slow on purpose (about 4 customers a
second here), so it is done once: the three databases are then dumped to tools/load/.snapshot/, and
run.py restores them before every load run.

    docker compose -p four-party-demo -f platform/compose/compose.yaml -f tools/load/compose.load.yaml \\
      --profile demo up -d --build --wait
    python tools/load/seed.py [customers]          # default 2000
    python tools/load/seed.py extras               # only add the extras below to an existing snapshot

Writes .snapshot/cards.csv (number, expMonth, expYear) for Gatling's feeder, and .snapshot/<product>.dump.
Also the extras for PL6c's hot spots: .snapshot/hot.csv, one card with €50,000 behind it and the highest
limits Cais allows, and .snapshot/merchants.csv (code, key), 20 more merchants at the processor.
Env: COMPOSE_PROJECT and the URLs of the demo checks. Standard library only.
"""
import concurrent.futures
import csv
import os
import subprocess
import sys
import time
import uuid

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.join(HERE, "..", "..")
sys.path.insert(0, os.path.join(HERE, "..", "demo"))
from m1_check import NEOBANK, PASSWORD, call  # noqa: E402
from m2_check import OPERATOR_KEY, PROCESSOR, PROJECT  # noqa: E402

SNAPSHOT = os.path.join(HERE, ".snapshot")
PRODUCTS = ("neobank", "network", "processor")
TOP_UP = 100_000  # €1,000 per customer: thousands of €0.50-€5.00 payments without running dry
PARALLEL = 32
HOT_TOP_UPS = 5  # of €10,000, the most one top-up can be
MERCHANTS = 20


class Failed(Exception):
    pass


def ok(status, expected, step):
    if status not in expected:
        raise Failed(f"{step}: {status}")


def log_in(email):
    status, session, _ = call("POST", f"{NEOBANK}/v1/sessions", {"email": email, "password": PASSWORD})
    ok(status, (200,), "log in")
    return session["accessToken"]


def customer(top_ups=1, amount=TOP_UP, limits=None):
    """One customer with €1,000 and a card; returns the card for the feeder."""
    email = f"load-{uuid.uuid4()}@example.com"
    status, _, _ = call("POST", f"{NEOBANK}/v1/users",
                        {"email": email, "password": PASSWORD, "firstName": "Ana", "lastName": "Silva",
                         "dateOfBirth": "1990-05-17"}, key=str(uuid.uuid4()))
    ok(status, (201,), "sign up")
    token = log_in(email)
    for _ in range(60):
        if call("GET", f"{NEOBANK}/v1/users/me", token=token)[1].get("status") == "ACTIVE":
            break
        time.sleep(1)
    else:
        raise Failed("identity check")
    token = log_in(email)  # the token carries the status it was issued with
    account = call("GET", f"{NEOBANK}/v1/accounts", token=token)[1]["data"][0]["id"]
    for _ in range(top_ups):
        status, _, _ = call("POST", f"{NEOBANK}/v1/accounts/{account}/top-ups",
                            {"amount": {"amountMinor": amount, "currency": "EUR"}}, token, str(uuid.uuid4()))
        ok(status, (200, 201), "top up")
    status, card, _ = call("POST", f"{NEOBANK}/v1/cards", {"name": "Load"}, token, str(uuid.uuid4()))
    ok(status, (201,), "card")
    if limits:
        status, _, _ = call("PATCH", f"{NEOBANK}/v1/cards/{card['id']}", {"limits": limits}, token)
        ok(status, (200,), "limits")
    details = call("GET", f"{NEOBANK}/v1/cards/{card['id']}/details", token=token)[1]
    return details["number"], details["expMonth"], details["expYear"]


def attempt(_):
    for _ in range(3):
        try:
            return customer()
        except (Failed, OSError, KeyError, TypeError):
            time.sleep(1)
    return None


def extras():
    """The hot card and the extra merchants (PL6c), in the running databases."""
    hot = customer(HOT_TOP_UPS, 1_000_000, {"perPaymentMinor": 500_000, "dailyMinor": 1_000_000})
    with open(os.path.join(SNAPSHOT, "hot.csv"), "w", newline="") as out:
        csv.writer(out).writerows([["number", "expMonth", "expYear"], hot])
    merchants = []
    for n in range(1, MERCHANTS + 1):
        code = f"load-{n:02d}"
        status, _, _ = call("PUT", f"{PROCESSOR}/admin/v1/merchants/{code}",
                            {"name": f"Load Shop {n}", "mcc": "5814", "city": "Porto", "country": "PT"}, OPERATOR_KEY)
        ok(status, (200, 201), f"merchant {code}")
        status, key, _ = call("PUT", f"{PROCESSOR}/admin/v1/merchants/{code}/api-keys/load", None, OPERATOR_KEY)
        ok(status, (201,), f"key of {code} (seed extras on a snapshot that has none)")
        merchants.append([code, key["key"]])
    with open(os.path.join(SNAPSHOT, "merchants.csv"), "w", newline="") as out:
        csv.writer(out).writerows([["code", "key"], *merchants])
    print(f"  ok    a hot card with €{HOT_TOP_UPS * 10_000:,} and {MERCHANTS} more merchants")


def dump(product):
    with open(os.path.join(SNAPSHOT, f"{product}.dump"), "wb") as out:
        subprocess.run(["docker", "compose", "-p", PROJECT, "-f", "platform/compose/compose.yaml", "exec", "-T",
                        f"{product}-db", "pg_dump", "-U", product, "-d", product, "-Fc"],
                       stdout=out, check=True, cwd=ROOT)


def main():
    if sys.argv[1:] == ["extras"]:
        from run import restore  # the snapshot as it is, then the extras on top of it
        os.chdir(ROOT)
        restore()
        extras()
        for product in PRODUCTS:
            dump(product)
        return
    target = int(sys.argv[1]) if len(sys.argv) > 1 else 2000
    os.makedirs(SNAPSHOT, exist_ok=True)
    started = time.time()
    cards = []
    with concurrent.futures.ThreadPoolExecutor(PARALLEL) as pool:
        while len(cards) < target:
            made = [c for c in pool.map(attempt, range(target - len(cards))) if c]
            cards += made
            print(f"  ..    {len(cards)}/{target} customers after {time.time() - started:.0f} s", flush=True)
            if not made:
                sys.exit("  FAIL  no customer could be made: is the demo up?")
    with open(os.path.join(SNAPSHOT, "cards.csv"), "w", newline="") as out:
        writer = csv.writer(out)
        writer.writerow(["number", "expMonth", "expYear"])
        writer.writerows(cards)
    extras()
    for product in PRODUCTS:
        dump(product)
    print(f"  ok    {len(cards)} customers seeded and snapshotted in {time.time() - started:.0f} s")


if __name__ == "__main__":
    main()
