# 0038: Kubernetes with plain manifests and Kustomize, and rolling deploys that drop no request

- **Status:** Accepted
- **Date:** 2026-12-08
- **Scope:** Platform; every product's API and pages

## Context

PL4 runs the system as production would: on Kubernetes, more than one pod of each service, deployed
without downtime. Compose (M1) stays the development loop. The questions are how manifests are
written and shared between environments, and what a rolling deploy must do so that no request in
flight fails: a card payment crosses the till, the terminal page, the processor, the network and the
neobank, and a dropped request there is a failed payment at a shop.

## Decision

**Manifests:** plain YAML per product (`platform/k8s/base/<product>`), with Kustomize overlays for
`dev` (one of everything) and `prod-like` (two of every serving pod, spread over nodes, a
PodDisruptionBudget of one, CPU limits). The host NodePorts are a Kustomize component, so `dev` and
CI's `kind-ci` (prod-like plus ports) share them. No Helm: there is one deployment of each product and
nothing to template that an overlay can't patch. Each product keeps its own Postgres (ADR 0002), a
one-replica StatefulSet; a managed database would replace it in production.

**Rolling deploys drop no request.** Every serving Deployment has:
- `maxUnavailable: 0`, `maxSurge: 1`: a new pod is added before an old one goes.
- Spring Boot's probes (`management.endpoint.health.probes.enabled`). **Readiness** includes the
  database: a pod that can't reach it gets no traffic. **Liveness** doesn't: a database outage must
  not restart every pod. A startup probe gives the JVM and Flyway up to three minutes.
- On the way out, a `preStop` **sleep of 10 s** first: the pod keeps serving while its endpoint is
  removed from every node's routing, which happens asynchronously. Only then SIGTERM, and Spring's
  **graceful shutdown** (`server.shutdown: graceful`) finishes the requests in flight, up to 20 s
  (`spring.lifecycle.timeout-per-shutdown-phase`). `terminationGracePeriodSeconds: 45` covers both.
- Calls between products use pooled keep-alive connections, which can outlive the endpoint's
  removal. The JDK client's idle connections are dropped after 5 s (`jdk.httpclient.keepalive.timeout`,
  set in the manifests), shorter than the preStop sleep, so by SIGTERM no idle one points at the pod.

**More than one replica is safe** because the background work was already built for it: every
outbox and worker claims rows with `FOR UPDATE SKIP LOCKED`, settlement and clearing runs take an
advisory or row lock, the processor's dispute poll moves its cursor under a lock (PR7), and Flyway
locks its own migrations. The development bootstraps (the dev merchant, the network's members) are
upserts; two pods racing on the first start may fail one, which restarts and finds them there.

**Tested in CI:** `.github/workflows/k8s.yml` builds the images, starts kind (two workers) with
`helm/kind-action`, applies `kind-ci`, runs the M1 checklist, then `tools/k8s/rolling_check.py`:
payments keep going while each API and page restarts, and the run fails on one failed request or a
balance that doesn't match the approved payments.

## Consequences

- A deploy is `kubectl apply -k overlays/prod-like` with the release's image tags; rollbacks are
  `kubectl rollout undo`.
- A deploy takes at least the preStop sleep per pod; a slow shutdown costs time, never requests.
- Secrets in `base` are the development values Compose already publishes; a real deployment supplies
  its own (an external secret store), which the overlays don't model.
- Observability (metrics, dashboards, traces) is PL5.
