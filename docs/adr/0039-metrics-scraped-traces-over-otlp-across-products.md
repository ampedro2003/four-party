# 0039: Metrics are scraped by Prometheus; traces cross products as W3C trace context over OTLP

- **Status:** Accepted
- **Date:** 2026-12-08
- **Scope:** Every product's API; the Compose demo

## Context

PL5 makes the running system observable. A card payment crosses the till, the processor, the network
and the neobank. When one is slow or failing, the question is which hop, for which request. Each
product must stay independent (ADR 0002): no shared library, no product-specific agent.

## Decision

**Metrics: pulled by Prometheus.** Each API adds Micrometer's Prometheus registry and serves
`/actuator/prometheus`, open like the health probes (operational numbers only: paths are templates,
ids collapsed). Request latency is recorded as histograms (`http.server.requests`,
`http.client.requests`), so percentiles aggregate across pods. Metrics are not pushed over OTLP.

**Traces: Spring Boot's OpenTelemetry starter.** Every request is a span (sampling 1.0 in this
project), exported over OTLP/HTTP when `MANAGEMENT_OPENTELEMETRY_TRACING_EXPORT_OTLP_ENDPOINT` is
set; without it, spans are made but not exported, so tests and plain Compose need nothing. Log lines
carry `traceId` and `spanId`.

**Across products: W3C `traceparent`.** Calls between products use the JDK `HttpClient`, which
Spring doesn't instrument; each product wraps its own client in Micrometer's `MicrometerHttpClient`
(three lines, kept in each product), so every call is a client span and sends `traceparent`. The
receiving product's server span continues it. The processor's webhook client is not wrapped: a
merchant's endpoint is not ours to trace into. The metrics name the call by path with any segment of
8+ characters containing a digit collapsed to `{id}`, so ids never become label values.

**The demo stack** (`platform/compose/observability.yaml`, an overlay like the simulator's): Jaeger
(OTLP in, traces UI), Prometheus (scrapes the three APIs every 5 s), Grafana with both as provisioned
data sources and a provisioned "Four-party" dashboard: up, request rate, 5xx, p95 by endpoint, calls
between products by outcome and p95, database connections, heap, CPU.

## Consequences

- `tools/demo/pl5_check.py`, in CI's end-to-end workflow: one payment is one trace with spans from
  all three products; Prometheus scrapes all three; Grafana has the dashboard and both sources.
- Anyone who can reach an API can read its metrics. In a real deployment `/actuator` would be served
  on a management port inside the cluster only.
- Sampling every request is fine at demo volume; production would sample at the edge (the till's
  proxy or an ingress) and let the decision flow in `traceparent`.
- Kubernetes (ADR 0038) gets the same metrics and spans; wiring a collector and Prometheus there
  (ServiceMonitors, an OTel collector) is left for when there is a real cluster to run them in.
