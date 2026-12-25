"""Runs one load test against the Compose demo, then proves no payment was lost or charged twice (PL6).

    python tools/load/run.py ramp   [start=10 step=10 steps=10 stepSeconds=30]
    python tools/load/run.py steady [rate=50 seconds=300]
    python tools/load/run.py spike  [rate=50 spike=120 spikeSeconds=60 seconds=240]   # does it recover?
    python tools/load/run.py check tools/load/target/results/<run>.json   # settle and check a run again

Options for any profile (PL6c):
    hotShare=30          the percentage of payments made on one card (seed.py's hot card)
    merchants=20         spread payments over that many of seed.py's merchants, instead of one
    faults=none|slow|down|lost   break the issuer's link for faultSeconds (default 60) from faultAt
                         (default 120) seconds into the run: slow answers (2 s, a fifth of them), no
                         answers at all (503), or lost answers (5%, after Cais acted). Needs the
                         simulator's proxy: LOAD_COMPOSE_EXTRA=platform/compose/simulator.yaml
    clearEvery=600       run clearing every that many seconds while the load runs, as a busy day would
    maxP99=2000          fail the run if authorization p99 is above that many milliseconds (CI's smoke test)

1. Restores the databases seeded by seed.py, so every run starts from the same state.
2. Runs Gatling's PaymentsSimulation with the given profile, sampling each container's CPU meanwhile.
3. Clears and settles everything, then checks the global invariants over every payment of the run.
4. Prints throughput and latency per second of the run and writes them, with the CPU samples and the
   invariants, to tools/load/target/results/<profile>-<time>.json.

Exits non-zero if an invariant breaks: such a run has no result, whatever its throughput.
Env: COMPOSE_PROJECT and the URLs of the demo checks; LOAD_COMPOSE_EXTRA, comma-separated compose
files to add (tools/load/compose.profile.yaml to profile a run). Standard library only.
"""
import glob
import json
import os
import re
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "..", ".."))
sys.path.insert(0, os.path.join(HERE, "..", "demo"))
from m1_check import call, eventually  # noqa: E402
from m2_check import MERCHANT_KEY, NETWORK, OPERATOR_KEY, PROCESSOR, PROJECT  # noqa: E402

FAULTS = os.environ.get("FAULTS_URL", "http://localhost:9090")
CAIS = "http://neobank:8080/network"
CAIS_THROUGH_FAULTS = "http://faults:9090/neobank/network"
ISSUER_AUTHORIZATIONS = {"route": "neobank", "method": "POST", "path": "/network/v1/authorizations"}
FAULT_RULES = {  # what each faults= option does to the network's authorizations at Cais
    "none": [],  # through the proxy, nothing broken: the baseline the others compare with
    "slow": [{**ISSUER_AUTHORIZATIONS, "action": "delay", "ms": 2_000, "p": 0.2}],
    "down": [{"route": "neobank", "method": "POST", "path": "/network/", "action": "error", "status": 503}],
    "lost": [{**ISSUER_AUTHORIZATIONS, "action": "drop_reply", "p": 0.05}],
}

SNAPSHOT = os.path.join(HERE, ".snapshot")
COMPOSE = ["docker", "compose", "-p", PROJECT, "-f", "platform/compose/compose.yaml",
           "-f", "platform/compose/observability.yaml", "-f", "tools/load/compose.load.yaml",
           *[arg for extra in os.environ.get("LOAD_COMPOSE_EXTRA", "").split(",") if extra for arg in ("-f", extra)],
           "--profile", "demo"]
APIS = ("neobank", "network", "processor")
MVNW = "mvnw.cmd" if os.name == "nt" else "./mvnw"
PROMETHEUS = os.environ.get("PROMETHEUS_URL", "http://localhost:9091")
AUTHORIZE = 'job="processor",method="POST",uri="/v1/payments"'
TIMELINE = {  # what the services saw, per 10 s of the run (Prometheus scrapes every 5 s)
    "payments/s": f'sum(rate(http_server_requests_seconds_count{{{AUTHORIZE}}}[10s]))',
    "p99 ms": f'1000 * histogram_quantile(0.99, sum by (le) (rate(http_server_requests_seconds_bucket{{{AUTHORIZE}}}[10s])))',
    "pool waits": 'max by (job) (hikaricp_connections_pending)',
    "pool busy": 'max by (job) (hikaricp_connections_active)',
}


def sql(product, query):
    out = subprocess.run(COMPOSE + ["exec", "-T", f"{product}-db", "psql", "-U", product, "-d", product, "-tAc", query],
                         capture_output=True, text=True, cwd=ROOT)
    if out.returncode != 0:
        raise RuntimeError(f"{product}: {out.stderr.strip()} in: {query}")
    return out.stdout.strip()


def number(product, query):
    return int(sql(product, query) or 0)


def restore():
    subprocess.run(COMPOSE + ["stop", *APIS], check=True, cwd=ROOT, capture_output=True)
    for product in APIS:
        with open(os.path.join(SNAPSHOT, f"{product}.dump"), "rb") as dump:
            subprocess.run(COMPOSE + ["exec", "-T", f"{product}-db", "pg_restore", "-U", product, "-d", product,
                                      "--clean", "--if-exists", "--no-owner", "--single-transaction"],
                           stdin=dump, check=True, cwd=ROOT, capture_output=True)
        sql(product, "VACUUM ANALYZE")
    subprocess.run(COMPOSE + ["up", "-d", "--wait", "--wait-timeout", "180", *APIS], check=True, cwd=ROOT,
                   capture_output=True)
    print("  ok    the seeded databases are restored and the APIs are up")


class CpuSampler(threading.Thread):
    """Samples `docker stats` every few seconds: who used the CPU while the load ran."""

    def __init__(self):
        super().__init__(daemon=True)
        self.samples = []
        self.stop = threading.Event()

    def run(self):
        while not self.stop.is_set():
            out = subprocess.run(["docker", "stats", "--no-stream", "--format", "{{.Name}}\t{{.CPUPerc}}"],
                                 capture_output=True, text=True).stdout
            self.samples.append({line.split("\t")[0].removeprefix(f"{PROJECT}-").removesuffix("-1"):
                                 float(line.split("\t")[1].rstrip("%"))
                                 for line in out.splitlines() if "\t" in line and line.startswith(PROJECT)})
            self.stop.wait(5)

    def averages(self):
        names = {n for s in self.samples for n in s}
        steady = self.samples[len(self.samples) // 4:] or self.samples  # skip the warm-up quarter
        return {n: round(sum(s.get(n, 0) for s in steady) / len(steady)) for n in sorted(names)}


def what_runs():
    """The image each product runs, when it was built, and its connection pool: a result is only about
    the code that ran. Warns when an image is older than the last commit to its code, which is how
    PL6b found that image builds had been failing for days without anyone noticing."""
    running = {}
    for product in APIS:
        container = f"{PROJECT}-{product}-1"
        image = subprocess.run(["docker", "inspect", "-f", "{{.Image}}", container],
                               capture_output=True, text=True).stdout.strip()
        built = subprocess.run(["docker", "image", "inspect", "-f", "{{.Created}}", image],
                               capture_output=True, text=True).stdout.strip()
        # Only what goes into the image: a commit that changes just the tests doesn't make it stale.
        committed = subprocess.run(["git", "log", "-1", "--format=%cI", "--", f"{product}/api/src/main",
                                    f"{product}/api/pom.xml"],
                                   capture_output=True, text=True, cwd=ROOT).stdout.strip()
        running[product] = {"image": image[:19], "built": built[:19], "lastCommit": committed[:19]}
        if built and committed and _utc(built) < _utc(committed):
            print(f"  !!    {product}: image built {built[:19]}, older than its last commit {committed[:19]}: rebuild it")
    url = f"{PROMETHEUS}/api/v1/query?" + urllib.parse.urlencode({"query": "max by (job) (hikaricp_connections_max)"})
    with urllib.request.urlopen(url, timeout=30) as response:
        for series in json.loads(response.read())["data"]["result"]:
            if series["metric"].get("job") in running:
                running[series["metric"]["job"]]["pool"] = int(float(series["value"][1]))
    print(f"  ..    running: {running}")
    return running


def _utc(stamp):
    """Seconds since the epoch of an ISO 8601 time from Docker (nanoseconds, Z) or git (an offset)."""
    from datetime import datetime
    return datetime.fromisoformat(re.sub(r"\.\d+", "", stamp).replace("Z", "+00:00")).timestamp()


def gatling(profile, options):
    props = [f"-D{k}={v}" for k, v in options.items()]
    props += [f"-DhotCard={os.path.join(SNAPSHOT, 'hot.csv')}", f"-DmerchantsFile={os.path.join(SNAPSHOT, 'merchants.csv')}"]
    cards = os.path.join(SNAPSHOT, "cards.csv")
    times = os.path.join(HERE, "target", "times.json")
    subprocess.run([os.path.join(HERE, MVNW), "-q", "-B", "gatling:test",
                    "-Dgatling.simulationClass=dev.fourparty.load.PaymentsSimulation",
                    f"-Dprofile={profile}", f"-Dcards={cards}", f"-DtimesFile={times}", *props],
                   check=True, cwd=HERE, shell=os.name == "nt")
    report = max(glob.glob(os.path.join(HERE, "target", "gatling", "paymentssimulation-*")), key=os.path.getmtime)
    return report


def stats():
    """Count, errors and latency percentiles per request, as the simulation measured them."""
    with open(os.path.join(HERE, "target", "times.json"), encoding="utf-8") as data:
        return json.load(data)


def timeline(start, end):
    """Throughput, p99 and connection pools over the run, from Prometheus: the shape of a ramp."""
    rows = {}
    for label, query in TIMELINE.items():
        url = f"{PROMETHEUS}/api/v1/query_range?" + urllib.parse.urlencode(
            {"query": query, "start": start, "end": end, "step": "10"})
        with urllib.request.urlopen(url, timeout=30) as response:
            for series in json.loads(response.read())["data"]["result"]:
                job = series["metric"].get("job")
                for at, value in series["values"]:
                    if value != "NaN":
                        rows.setdefault(int(float(at) - start), {})[f"{label} {job}" if job else label] = round(float(value), 1)
    return [{"second": t, **rows[t]} for t in sorted(rows)]


def public_id(prefix, uuid_text):
    """The API's id for a database uuid (processor PublicId): prefix_ + the 128 bits in Crockford base32."""
    value, alphabet = int(uuid_text.replace("-", ""), 16), "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    return prefix + "_" + "".join(alphabet[(value >> (5 * i)) & 31] for i in range(25, -1, -1))


def void_leftovers(since):
    """Cancels the run's payments still AUTHORIZED, as a merchant voids sales it never finished. Under
    overload the load generator gives up on some authorizations that the products still complete; their
    holds are rightly open, and nobody else would release them."""
    keys = merchant_keys()
    leftovers = [row.split("|") for row in sql("processor", f"""
        SELECT p.id, m.code FROM payments p JOIN merchants m ON m.id = p.merchant_id
        WHERE p.created_at >= '{since}' AND p.status = 'AUTHORIZED'""").splitlines() if row]
    for payment, merchant in leftovers:
        status = call("POST", f"{PROCESSOR}/v1/payments/{public_id('pay', payment)}/cancel", None,
                      keys.get(merchant, MERCHANT_KEY), f"load-void-{payment}")[0]
        if status != 200:
            print(f"  FAIL  voiding {payment}: {status}")
            return False
    if leftovers:
        print(f"  ..    voided {len(leftovers)} payments the load generator gave up on", flush=True)
    return True


def merchant_keys():
    """Each seeded merchant's key by code (seed.py extras); the demo merchant's is MERCHANT_KEY."""
    path = os.path.join(SNAPSHOT, "merchants.csv")
    if not os.path.exists(path):
        return {}
    with open(path, encoding="utf-8") as rows:
        return {code: key for code, key in (line.strip().split(",") for line in list(rows)[1:] if line.strip())}


def set_faults(rules):
    """Replaces the fault proxy's rules (none: heal)."""
    request = urllib.request.Request(f"{FAULTS}/_faults/rules", data=json.dumps(rules).encode(), method="PUT",
                                     headers={"Content-Type": "application/json"})
    urllib.request.urlopen(request, timeout=10).read()


def route_cais(endpoint):
    """Points the network at Cais, directly or through the fault proxy: the snapshot has it direct."""
    status, member, _ = call("PUT", f"{NETWORK}/v1/members/cais",
                             {"name": "Cais", "role": "ISSUER", "endpoint": endpoint}, OPERATOR_KEY)
    if status not in (200, 201) or member["endpoint"] != endpoint:
        raise RuntimeError(f"pointing the network at Cais through {endpoint}: {status} {member}")


class Faults(threading.Thread):
    """Breaks the issuer's link for a while in the middle of the run, then heals it."""

    def __init__(self, name, at, seconds):
        super().__init__(daemon=True)
        self.name_, self.at, self.seconds, self.stop = name, at, seconds, threading.Event()
        self.window = None

    def run(self):
        if self.stop.wait(self.at):
            return
        started = time.time()
        set_faults(FAULT_RULES[self.name_])
        print(f"  ..    faults on: {self.name_} for {self.seconds} s", flush=True)
        self.stop.wait(self.seconds)
        set_faults([])
        self.window = (started, time.time())
        print("  ..    faults off: healed", flush=True)


class Clearing(threading.Thread):
    """Runs clearing every few minutes while the load runs, as an operator would on a busy day, and
    records how long each run took and how many payments it presented."""

    def __init__(self, every):
        super().__init__(daemon=True)
        self.every, self.stop, self.runs = every, threading.Event(), []

    def run(self):
        while not self.stop.wait(self.every):
            started, records = time.time(), 0
            for _ in range(1000):
                status, runs = operator("POST", f"{PROCESSOR}/admin/v1/clearing-runs")
                if status != 200 or not runs["data"]:
                    break
                records += sum(r["recordCount"] for r in runs["data"])
            self.runs.append({"at": round(started), "seconds": round(time.time() - started), "records": records})
            print(f"  ..    clearing during the load: {records} payments in {time.time() - started:.0f} s", flush=True)


def drain(since, holds=True, stuck=120):
    """Waits until the run is fully worked through: no payment still in flight at the processor, and every
    hold of a cancelled or failed payment released at the issuer. Under load the reversal outboxes fall
    behind (a cancel answers at once; its reversal reaches the issuer later), so this can take minutes.
    With holds=False, waits only for the payments in flight. Gives up only if nothing moves for `stuck`
    seconds: then the invariants show what is left."""
    last, quiet = None, time.time()
    while time.time() - quiet < stuck:
        try:
            healthy = call("GET", f"{PROCESSOR}/actuator/health")[0] == 200
            busy = number("processor", f"SELECT count(*) FROM payments WHERE created_at >= '{since}' AND status = 'RECEIVED'")
            # Authorized and captured payments keep their hold until clearing turns it into a CLEARED one
            # (clearEvery= clears during the load); only the others' holds must be released.
            held = number("neobank", f"""
                SELECT count(*) FROM card_authorizations WHERE created_at >= '{since}' AND status IN ('APPROVED', 'CLEARED')""")
            authorized = number("processor", f"""
                SELECT count(*) FROM payments WHERE created_at >= '{since}' AND status IN ('AUTHORIZED', 'CAPTURED', 'SETTLED')""")
            if healthy and busy == 0 and (held == authorized or not holds):
                return True
            if (busy, held) != last:
                last, quiet = (busy, held), time.time()
                print(f"  ..    draining: {busy} in flight, {held - authorized} holds still to release", flush=True)
        except OSError:
            pass
        time.sleep(5)
    print(f"  FAIL  draining: nothing moved for {stuck} s")
    return False


def operator(method, url, body=None, key=None):
    """An operator call that may take minutes: one clearing run carries every payment of the run."""
    headers = {"Content-Type": "application/json", "Authorization": f"Bearer {OPERATOR_KEY}"}
    if key:
        headers["Idempotency-Key"] = key
    request = urllib.request.Request(url, data=json.dumps(body).encode() if body is not None else None,
                                     method=method, headers=headers)
    try:
        with urllib.request.urlopen(request, timeout=900) as response:
            text = response.read().decode()
            return response.status, json.loads(text) if text else None
    except urllib.error.HTTPError as error:
        text = error.read().decode()
        return error.code, json.loads(text) if text else None


def settle_all():
    """Clears every captured payment and closes one settlement cycle, as an operator's day-end would."""
    started, records = time.time(), 0
    for _ in range(1000):  # batches of up to 500: a busy day's 100,000 captures are 200 of them
        status, runs = operator("POST", f"{PROCESSOR}/admin/v1/clearing-runs")
        if status != 200 or not runs["data"]:
            break
        records += sum(r["recordCount"] for r in runs["data"])
    DRAIN["clearing"] = {"records": records, "seconds": round(time.time() - started)}
    print(f"  ..    cleared {records} payments in {time.time() - started:.0f} s", flush=True)
    status, cycle = operator("POST", f"{NETWORK}/v1/settlement-cycles", key=str(uuid.uuid4()))
    if status != 201:
        return False
    acquirer = next((p for p in cycle["positions"] if p["role"] == "ACQUIRER"), None)
    issuer = next((p for p in cycle["positions"] if p["role"] == "ISSUER" and p["member"] == "cais"), None)
    if acquirer:
        eventually(lambda: operator("POST", f"{PROCESSOR}/admin/v1/settlement-polls")[0] == 200 and number(
            "processor", f"SELECT count(*) FROM settlement_reports WHERE report_id = '{acquirer['reportId']}'") == 1, 60, 1)
    if issuer:
        eventually(lambda: number(
            "neobank", f"SELECT count(*) FROM settlement_reports WHERE report_id = '{issuer['reportId']}'") == 1, 60, 1)
    return True


def invariants(since, balances_before):
    """The simulator's global invariants (ADR 0035), as set queries over every payment of the run."""
    results = {}

    def check(name, holds, detail=""):
        results[name] = bool(holds)
        print(f"  {'ok  ' if holds else 'FAIL'}  {name} {'' if holds else detail}")

    for product in ("neobank", "processor"):
        total = number(product, "SELECT coalesce(sum(amount_minor), 0) FROM ledger_entries")
        check(f"{product}: the ledger sums to zero", total == 0, total)
    open_holds = number("neobank", f"""
        SELECT count(*) FROM card_authorizations WHERE created_at >= '{since}' AND status = 'APPROVED'""")
    check("no hold is left open", open_holds == 0, open_holds)
    captured = number("processor", f"""
        SELECT coalesce(sum(captured_amount_minor), 0) FROM payments
        WHERE created_at >= '{since}' AND status = 'SETTLED'""")
    after = number("neobank", "SELECT coalesce(sum(balance_minor), 0) FROM accounts WHERE kind = 'CUSTOMER'")
    check("customers paid exactly what was captured", balances_before - after == captured,
          f"balances fell {balances_before - after}, captured {captured}")
    unsettled = number("processor", f"""
        SELECT count(*) FROM payments WHERE created_at >= '{since}' AND status = 'CAPTURED'""")
    check("every captured payment is settled", unsettled == 0, unsettled)
    settled = number("processor", f"SELECT count(*) FROM payments WHERE created_at >= '{since}' AND status = 'SETTLED'")
    network = sql("network", f"""
        SELECT count(*) || ',' || count(DISTINCT acquirer_record_id) FROM clearing_records
        WHERE created_at >= '{since}' AND type = 'SALE'""").split(",")
    check("each sale cleared exactly once at the network", int(network[0]) == int(network[1]) == settled,
          f"records {network[0]}, distinct {network[1]}, settled payments {settled}")
    cais = sql("neobank", f"""
        SELECT count(*) || ',' || count(DISTINCT original_message_id) FROM card_clearings
        WHERE created_at >= '{since}' AND type = 'SALE'""").split(",")
    check("each sale cleared exactly once at Cais", int(cais[0]) == int(cais[1]) == settled,
          f"records {cais[0]}, distinct {cais[1]}, settled payments {settled}")
    for product in ("processor", "neobank"):
        unmatched = number(product, f"""
            SELECT count(*) FROM settlement_reports WHERE received_at >= '{since}' AND reconciliation <> 'MATCHED'""")
        check(f"{product}: every settlement report reconciles", unmatched == 0, unmatched)
    unbalanced = sql("network", f"""
        SELECT string_agg(c.id::text, ',') FROM settlement_cycles c
        WHERE c.closed_at >= '{since}' AND
          (SELECT coalesce(sum(net_minor), 0) FROM settlement_positions p WHERE p.cycle_id = c.id)
          + (SELECT coalesce(sum(r.issuer_fee_minor + r.acquirer_fee_minor), 0)
              FROM clearing_records r WHERE r.cycle_id = c.id) <> 0""")
    check("the network: issuers pay what acquirers receive plus fees", not unbalanced, unbalanced)
    return results


DRAIN = {}


def finish(since, balances_before):
    """Drains, settles and checks one run; a run counts only if every invariant holds."""
    print("Settling everything")
    try:
        started = time.time()
        settled = drain(since, holds=False) and void_leftovers(since) and drain(since)
        # How long after the load stopped the last hold of a cancelled payment was released.
        DRAIN["seconds"] = round(time.time() - started)
        print(f"  ..    drained in {DRAIN['seconds']} s", flush=True)
        settled = settled and settle_all()
    except OSError as error:
        print(f"  FAIL  settling: {error}")
        settled = False
    print("Invariants across the products")
    return invariants(since, balances_before) if settled else {"the run is drained and settled": False}


def check(path):
    """Settles and checks an earlier run again, from its results file."""
    os.chdir(ROOT)
    with open(path, encoding="utf-8") as data:
        result = json.load(data)
    result["invariants"] = finish(result["since"], result["balancesBefore"])
    with open(path, "w", encoding="utf-8") as out:
        json.dump(result, out, indent=2)
    if not all(result["invariants"].values()):
        sys.exit(1)


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    if len(sys.argv) == 3 and sys.argv[1] == "check":
        return check(sys.argv[2])
    if len(sys.argv) < 2 or sys.argv[1] not in ("ramp", "steady", "spike"):
        sys.exit(__doc__)
    profile = sys.argv[1]
    options = dict(arg.split("=", 1) for arg in sys.argv[2:])
    os.chdir(ROOT)
    restore()
    faults = options.pop("faults", None)
    if faults:
        set_faults([])
        route_cais(CAIS_THROUGH_FAULTS)
    running = what_runs()
    since = sql("processor", "SELECT now()")
    balances_before = number("neobank", "SELECT coalesce(sum(balance_minor), 0) FROM accounts WHERE kind = 'CUSTOMER'")
    sampler = CpuSampler()
    sampler.start()
    max_p99 = int(options.pop("maxP99", 0))
    breaker = Faults(faults, int(options.pop("faultAt", 120)), int(options.pop("faultSeconds", 60))) if faults else None
    clearing = Clearing(int(options.pop("clearEvery"))) if "clearEvery" in options else None
    for thread in (breaker, clearing):
        if thread:
            thread.start()
    started = time.time()
    try:
        report = gatling(profile, options)
    finally:
        sampler.stop.set()
        for thread in (breaker, clearing):
            if thread:
                thread.stop.set()
        if clearing:
            clearing.join()  # a clearing run in progress finishes before the load's payments are settled
        if faults:
            set_faults([])
    seconds = round(time.time() - started)
    time.sleep(10)  # one more scrape after the last payment
    shape = timeline(started, time.time())
    numbers = stats()
    outcomes = dict(line.split("|") for line in sql("processor", f"""
        SELECT status, count(*) FROM payments WHERE created_at >= '{since}' GROUP BY status""").splitlines())
    print(f"  ..    payments: {outcomes}")
    for name, s in numbers.items():
        print(f"  ..    {name}: {s}")
    print(f"  ..    average CPU % by container: {sampler.averages()}")
    for row in shape[::3]:
        print("  ..    " + "  ".join(f"{k}={v}" for k, v in row.items() if not k.startswith("pool busy")))
    results = finish(since, balances_before)
    if max_p99:
        p99 = numbers["authorize"]["p99"]
        results[f"authorization p99 is at most {max_p99} ms"] = p99 <= max_p99
        print(f"  {'ok  ' if p99 <= max_p99 else 'FAIL'}  authorization p99 {p99} ms, at most {max_p99} ms")
    if faults:
        route_cais(CAIS)
    os.makedirs(os.path.join(HERE, "target", "results"), exist_ok=True)
    name = f"{profile}-{time.strftime('%Y%m%d-%H%M%S')}.json"
    with open(os.path.join(HERE, "target", "results", name), "w", encoding="utf-8") as out:
        json.dump({"profile": profile, "options": options, "seconds": seconds, "report": os.path.relpath(report, ROOT),
                   "since": since, "balancesBefore": balances_before, "running": running,
                   "payments": outcomes, "requests": numbers, "timeline": shape, "cpu": sampler.averages(),
                   "cpuSamples": sampler.samples, "drainSeconds": DRAIN.get("seconds"),
                   "faults": faults and {"name": faults, "window": breaker.window and
                                         [round(t - started) for t in breaker.window]},
                   "clearingDuringLoad": clearing and clearing.runs, "clearing": DRAIN.get("clearing"),
                   "invariants": results}, out, indent=2)
    print(f"  ..    results: tools/load/target/results/{name}")
    if not all(results.values()):
        sys.exit(1)


if __name__ == "__main__":
    main()
