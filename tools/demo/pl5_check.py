#!/usr/bin/env python3
"""The PL5 observability check (docs/design/PL5-observability.md), run against the Compose demo with
the observability overlay: one card payment at the till becomes one trace that crosses the processor,
the network and the neobank; Prometheus scrapes all three; Grafana serves the dashboard on both.

    docker compose -p four-party-demo -f platform/compose/compose.yaml \
      -f platform/compose/observability.yaml --profile demo up -d --build --wait
    python tools/demo/pl5_check.py

Env: the URLs of m1_check.py, JAEGER_URL (http://localhost:16686), PROMETHEUS_URL
(http://localhost:9091), GRAFANA_URL (http://localhost:3000). Standard library only.
"""

import json
import os
import sys
import time
import urllib.parse
import urllib.request

from m1_check import Customer, eventually, expect, open_session, pay

JAEGER = os.environ.get("JAEGER_URL", "http://localhost:16686")
PROMETHEUS = os.environ.get("PROMETHEUS_URL", "http://localhost:9091")
GRAFANA = os.environ.get("GRAFANA_URL", "http://localhost:3000")
PRODUCTS = {"processor", "network", "neobank"}


def get(url):
    try:
        with urllib.request.urlopen(url, timeout=10) as response:
            return json.loads(response.read().decode())
    except Exception as error:  # not up yet, or not there: the caller retries or fails
        return {"error": str(error)}


def services(trace):
    return {p["serviceName"] for p in trace.get("processes", {}).values()}


def trace_across_products(after_us):
    """The newest processor trace since the payment that has spans from every product."""
    query = urllib.parse.urlencode({"service": "processor", "limit": 50, "lookback": "15m"})
    for trace in get(f"{JAEGER}/api/traces?{query}").get("data") or []:
        started = min(s["startTime"] for s in trace["spans"])
        if started >= after_us and PRODUCTS <= services(trace):
            return trace
    return None


def main():
    sys.stdout.reconfigure(encoding="utf-8")

    print("1. Prometheus scrapes every product")
    def all_up():
        result = get(f"{PROMETHEUS}/api/v1/query?query=up").get("data", {}).get("result", [])
        return {r["metric"]["job"] for r in result if r["value"][1] == "1"} >= PRODUCTS
    expect(eventually(all_up, 60, 1), "neobank, network and processor are up in Prometheus")

    print("2. A card payment at the till")
    customer = Customer()
    started_us = int(time.time() * 1_000_000) - 2_000_000
    session = open_session(1_250)
    status, paid, _ = pay(session, customer.card, "pl5-tap")
    expect(status == 201 and paid["status"] == "COMPLETED", "the terminal shows Approved", paid)

    print("3. One trace follows it across the products")
    trace = eventually(lambda: trace_across_products(started_us), 60, 1)
    expect(trace, "Jaeger has a trace with spans from the processor, the network and the neobank")
    names = sorted({s["operationName"] for s in trace["spans"]})
    print(f"        trace {trace['traceID']}: {len(trace['spans'])} spans, e.g. {names[:6]}")
    expect(len({s["traceID"] for s in trace["spans"]}) == 1, "every span is in the same trace")

    print("4. The calls between products are measured")
    query = urllib.parse.quote('sum by (job) (http_client_requests_seconds_count)')
    jobs = eventually(lambda: {r["metric"]["job"] for r in get(f"{PROMETHEUS}/api/v1/query?query={query}")
                               .get("data", {}).get("result", [])} >= {"processor", "network"}, 30, 1)
    expect(jobs, "the processor's and the network's outgoing calls are in Prometheus")

    print("5. Grafana serves the dashboard on both sources")
    found = eventually(lambda: [d for d in get(f"{GRAFANA}/api/search?query=Four-party") if isinstance(d, dict)
                                and d.get("uid") == "four-party"] if isinstance(get(f"{GRAFANA}/api/search"), list) else None, 60, 1)
    expect(found, "the Four-party dashboard is provisioned")
    sources = get(f"{GRAFANA}/api/datasources")
    expect(isinstance(sources, list) and {s["uid"] for s in sources} >= {"prometheus", "jaeger"},
           "Prometheus and Jaeger are its data sources", sources)
    print("PL5 check passed")


if __name__ == "__main__":
    main()
