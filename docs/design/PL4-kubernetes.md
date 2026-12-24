# PL4: Kubernetes

Every product on Kubernetes ([ADR 0038](../adr/0038-kubernetes-with-kustomize-and-graceful-rolling-deploys.md)),
in `platform/k8s` ([README](../../platform/k8s/README.md)).

**Demo:** with the kind cluster up and `kind-ci` applied, run `tools/k8s/rolling_check.py`: a Cais
customer's card pays €0.10 at the till again and again, from two workers, while the neobank, the
network, the processor, the till and the terminal page each restart in turn (two pods each). The
check prints each restart and how many payments went through during it, and ends with zero failures
and the balance down by exactly the approved payments.

## Decisions

| Question | Decision |
|---|---|
| Templating | Plain manifests and Kustomize (base per product; overlays `dev`, `prod-like`, `kind-ci`; a host-ports component). No Helm |
| Databases | One Postgres StatefulSet per product, 1 Gi volume, its credentials in a Secret (the public dev values) |
| Images | `four-party/<name>:dev`, built from each product's existing Dockerfile and loaded into kind; overlays set the tag |
| Reaching it | Services named as in Compose (`neobank:8080`, `network:8081`, `processor:8082`), so the pages' nginx configs work unchanged; NodePorts mapped by kind to the Compose host ports, so the demo checks work unchanged |
| Probes | Startup and liveness on `/actuator/health/liveness`; readiness on `/actuator/health/readiness`, which includes the database. Pages: readiness on `/` |
| Shutdown | `preStop` sleep 10 s (APIs; 5 s pages), then Spring's graceful shutdown up to 20 s; grace period 45 s |
| Rollout | `maxUnavailable: 0`, `maxSurge: 1`; prod-like: 2 replicas, spread over nodes, PDB `minAvailable: 1` |
| Connections between products | JDK client idle keep-alive 5 s, below the preStop sleep, so no pooled connection outlives a pod's endpoint |
| Replicas and background work | Already safe: workers claim with `SKIP LOCKED`, runs and cursors lock, Flyway locks |

## What changed in the products

`application.yml` of the three APIs: `server.shutdown: graceful`,
`spring.lifecycle.timeout-per-shutdown-phase: 20s`, health probes enabled with the database in the
readiness group. Nothing else; Compose is unaffected.

## Tests

CI's `k8s` workflow: every overlay renders; the images build; kind starts with two workers; `kind-ci`
deploys and rolls out; the M1 checklist passes on Kubernetes; the rolling-restart check passes; the
chaos check (`tools/k8s/chaos_check.py`: pods and databases crashed under load) leaves every payment in
a known state and the simulator's global invariants holding.
Each API's own suite still runs its health smoke test.

## Known limits

- Secrets are the development values; an external secret store is not modelled.
- Postgres is a single pod per product; failover is out of scope (a managed database in production).
- No ingress: the host reaches the services through NodePorts. Ingress and TLS would come with a real
  domain.

## CI notes

The kind workflow runs the prod-like overlay on a CI runner's few CPUs. At prod-like CPU requests
(500m for each API replica) the extra pod a rolling update surges couldn't be scheduled ("Insufficient
cpu"), so a rollout never finished; the `kind-ci` overlay requests 125m instead, nothing else changed.
The rolling check also funds its customer with €1,000 and paces its two workers, so five rollouts
don't spend the balance before they end.


A graceful shutdown finishes the requests in flight, but it can't stop a client sending its next request
over a pooled keep-alive connection to the pod at the moment that pod closes it. The processor saw
that as "no answer" (`NETWORK_UNAVAILABLE`), about once per run once PL5's tracing slowed each call
a little. The processor's network client now sends a call again, once, when the connection fails
without a timeout. That is safe because every acquirer call is a resend-safe message (same id, same
answer, never a second hold). A timeout still goes to the payment's own timeout handling.
`HttpNetworkClientTest` resets the first connection and expects the answer.
