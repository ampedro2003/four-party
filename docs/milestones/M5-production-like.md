# M5: Production-like

**Demo:** the system runs on Kubernetes as production would, two of every serving pod. Card payments
keep going while every product is redeployed, and not one fails. One payment can be followed as a
single trace through the processor, the network and the neobank, and every product's traffic,
errors and latency are on one Grafana dashboard.

## Needs

| Stage | What |
|---|---|
| PL4 | Kubernetes: manifests and Kustomize, probes, graceful shutdown ([design](../design/PL4-kubernetes.md), ADR 0038) |
| PL5 | Observability: Prometheus, Grafana, OpenTelemetry traces ([design](../design/PL5-observability.md), ADR 0039) |

## Check

- CI's `k8s` workflow: kind, the prod-like overlay, the M1 checklist on Kubernetes, then
  `tools/k8s/rolling_check.py` (rolling restarts under payment load, zero failures).
- CI's `m1` workflow: the Compose demo with the observability overlay and `tools/demo/pl5_check.py`.
