# Kubernetes (PL4)

Every product on Kubernetes, as plain manifests with Kustomize overlays (ADR 0038,
[design](../../docs/design/PL4-kubernetes.md)). Compose stays the day-to-day dev loop; this is how the
system runs as it would in production, and what CI's `k8s` workflow tests rolling deploys against.

```
base/                 one directory per product: its Postgres, its API, its pages
  neobank/  network/  processor/  merchant-demo/
components/host-ports NodePorts that kind.yaml maps to the Compose host ports
overlays/dev          one of everything, on the host ports
overlays/prod-like    two of every serving pod, spread over nodes, disruption budgets, CPU limits
overlays/kind-ci      prod-like plus the host ports, for CI
kind.yaml             a local cluster: one control plane, two workers
```

## Run it locally

Needs [kind](https://kind.sigs.k8s.io/), `kubectl` (1.30+, for the `sleep` preStop) and Docker. It
uses the same host ports as the Compose demo, so stop that first.

```
kind create cluster --name four-party --config platform/k8s/kind.yaml
docker build -t four-party/neobank-api:dev neobank/api      # and network/api, processor/api,
                                                           # neobank/app (cais-app), processor/terminal,
                                                           # processor/dashboard, merchant-demo/till
kind load docker-image --name four-party four-party/neobank-api:dev ...
kubectl apply -k platform/k8s/overlays/dev
kubectl -n four-party rollout status deployment --timeout=600s
python tools/demo/m1_check.py
```

The Cais app is then on http://localhost:5173, the terminal page on :5174, the till on :5175 and the
dashboard on :5176, as with Compose. `kind delete cluster --name four-party` removes everything,
databases included.

## Rolling deploys

`python tools/k8s/rolling_check.py` (against `kind-ci`) keeps card payments going through every
product while it restarts each API and page in turn, and fails if a single request does. What makes
that hold is in ADR 0038: readiness that includes the database, `maxUnavailable: 0`, a `preStop`
sleep while the endpoint is removed, then Spring's graceful shutdown.

## Failures under load

`python tools/k8s/chaos_check.py` (against `kind-ci`, after the rolling check) is the harder case:
payments on 16 customers' cards keep coming while it crashes one pod of each API (SIGKILL from the
kind node: no `preStop`, no graceful shutdown, the endpoint still listed), rolls each API, crashes each
database, and crashes every network pod at once. Requests fail while a process is gone; the client
sends the same request again, with the same idempotency key, until something answers (a `409` "still
in progress" included). What must hold is the money: every payment ends in one known state, and once everything is
cleared and settled, the simulator's global invariants hold across the three products.
