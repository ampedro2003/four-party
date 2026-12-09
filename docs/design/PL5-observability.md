# PL5: Observability

Metrics, dashboards and traces across products ([ADR 0039](../adr/0039-metrics-scraped-traces-over-otlp-across-products.md)).

**Demo:** start the demo with the observability overlay, pay at the till, and open Jaeger
(http://localhost:16686): the payment is one trace from the processor's `POST /v1/...` through its
call to the network, the network's call to the neobank and the neobank's authorization. In Grafana
(http://localhost:3000, dashboard "Four-party") the same payment shows as traffic on every product
and a call between them; `tools/simulator/simulate.py` with a slow link shows up as the p95 of that
call rising.

## Decisions

| Question | Decision |
|---|---|
| Metrics | Micrometer → `/actuator/prometheus`, scraped; histograms for server and client requests |
| Traces | `spring-boot-starter-opentelemetry`, OTLP/HTTP when the endpoint is set; sampling 1.0 |
| Propagation | W3C `traceparent`, by wrapping each product's JDK `HttpClient` in `MicrometerHttpClient` |
| Cardinality | Client metrics name the path with id-like segments as `{id}`; server metrics use Spring's templates |
| Webhooks | Not traced into merchants' endpoints |
| Demo stack | `observability.yaml` overlay: Jaeger 2, Prometheus 3 (host port 9091), Grafana 12 with provisioned sources and dashboard |
| Logs | Unchanged, with `traceId`/`spanId` in every line; not shipped anywhere |

## Tests

- Processor `ObservabilityTest`: a payment's call to the (fake) network carries a W3C `traceparent`;
  `/actuator/prometheus` has the server and client request metrics, the client one by path.
- Each API's `HealthSmokeTest` still passes with tracing on and no exporter.
- `tools/demo/pl5_check.py` (CI, end to end): one trace spans all three products; Prometheus scrapes
  them; Grafana has the dashboard and both data sources.

## Known limits

- Kubernetes runs the instrumented APIs but no Prometheus, collector or Grafana (ADR 0039).
- No alerting rules; the "ALERT:" log lines stay the alerting surface.
- No domain metrics yet (approval rates, settlement differences); HTTP status by endpoint stands in.
