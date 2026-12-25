# Architecture Decision Records

One file per decision that is non-obvious, hard to reverse, or likely to be questioned later
("why didn't you just...?"). Create new ones with the `new-adr` skill, from
[0000-template.md](0000-template.md).

- Numbered in order, never reused. File name: `NNNN-short-title.md`.
- Status: `Proposed` → `Accepted` (the human decides) → optionally `Superseded by NNNN`.
- An accepted ADR is not edited for substance. To change a decision, write a new ADR that supersedes it.

## Index

| # | Decision | Status |
|---|---|---|
| [0001](0001-build-a-four-party-card-ecosystem.md) | Build a four-party card ecosystem | Accepted |
| [0002](0002-independent-products.md) | Products are independent and integrate only through contracts | Accepted |
| [0003](0003-monorepo.md) | One monorepo with hard product boundaries | Accepted |
| [0004](0004-tech-stack.md) | Tech stack (JPA by default, explicit SQL on money paths) | Accepted, amended by 0008 |
| [0005](0005-api-conventions.md) | Shared API conventions, enforced by a contract linter | Accepted |
| [0006](0006-code-quality-tooling.md) | Code quality tooling: Spotless, Error Prone, ArchUnit, pre-commit hook, CI | Accepted |
| [0007](0007-neobank-authentication-with-jwt.md) | Authenticate neobank users with short-lived JWTs | Accepted |
| [0008](0008-optimistic-locking-only-where-contended.md) | Version columns only on frequently updated state machines (amends 0004) | Accepted |
| [0009](0009-neobank-ledger-model.md) | Neobank ledger: journal entries, signed postings, internal accounts | Accepted |
| [0010](0010-negative-balances.md) | Customer balances go negative only through forced debits | Accepted |
| [0011](0011-neobank-concurrency-and-idempotency.md) | Neobank concurrency and idempotency | Accepted |
| [0012](0012-validate-responses-against-the-spec.md) | Validate real responses against the spec with the Atlassian OpenAPI validator | Accepted |
| [0013](0013-neobank-app-frontend-stack.md) | Neobank app: Vite, React, generated API types, plain CSS tokens | Accepted |
| [0014](0014-asynchronous-external-operations.md) | External money movements as guarded state machines driven by a polling worker | Accepted |
| [0015](0015-in-process-fakes-for-external-rails.md) | Fake the external bank and card provider in-process, driven by magic values | Accepted |
| [0016](0016-card-numbers-are-never-stored.md) | Never store funding card numbers; keep only a provider token and display data | Accepted |
| [0017](0017-withdraw-the-mock-top-up-outside-the-sandbox.md) | Withdraw the mock top-up outside the sandbox within v1 | Accepted |
| [0018](0018-issued-card-numbers-encrypted-cvv-derived.md) | Issued card numbers are encrypted at rest; the security code is derived, never stored | Accepted |
| [0019](0019-card-holds-are-ledger-postings.md) | A card authorization hold is a ledger posting to an internal holds account | Accepted |
| [0020](0020-network-messages-iso-8583-semantics-over-json.md) | Network messages carry ISO 8583 meaning over JSON and HTTP | Accepted |
| [0021](0021-network-to-member-authentication.md) | Members and the network authenticate each other with per-member bearer keys | Accepted |
| [0022](0022-network-member-registry-and-member-keys.md) | The network's member registry: prefix BIN ranges, and how member keys are kept | Accepted |
| [0023](0023-network-routing-timeouts-and-reversals.md) | The network forwards with a timeout, answers 91 when it can't reach the issuer, and reverses through an outbox | Accepted |
| [0024](0024-processor-merchant-api-keys.md) | Merchants authenticate with named secret API keys, stored as hashes and shown once | Accepted |
| [0025](0025-processor-payment-state-machine-and-unknown-outcomes.md) | Payments are a recorded state machine; an unknown network outcome is reversed and reported as failed | Accepted |
| [0026](0026-hosted-virtual-terminal-sessions.md) | The virtual terminal is a processor-hosted page opened through a session the merchant creates | Accepted |
| [0027](0027-till-keeps-its-key-behind-a-narrow-proxy.md) | The till keeps its API key in a narrow server-side proxy | Accepted |
| [0028](0028-clearing-is-checked-against-the-authorization-and-pushed-to-issuers.md) | Clearing records are checked against the authorization and pushed to issuers through an outbox | Accepted |
| [0029](0029-settlement-cycles-net-positions-and-fees.md) | Settlement runs in cycles of net positions, with fees per record in basis points | Accepted |
| [0030](0030-issuer-clearing-hold-expiry-and-settlement-accounting.md) | The issuer clears from the hold, debits late presentments, expires holds after 7 days and books settlement as reported | Accepted |
| [0031](0031-acquirer-clearing-settlement-and-merchant-payouts.md) | The processor clears captured payments daily, credits merchants only from settlement reports, and pays out per report | Accepted |
| [0032](0032-merchant-dashboard-signs-in-with-the-merchant-key.md) | The merchant dashboard is a static page that signs in with the merchant's secret key, kept only in the tab | Accepted |
| [0033](0033-refunds-are-credit-clearing-records.md) | Refunds are credit clearing records, netted at settlement | Accepted |
| [0034](0034-webhooks-through-a-transactional-outbox.md) | Webhooks are sent from a transactional outbox, signed, at least once | Accepted |
| [0035](0035-system-simulator-uses-a-fault-proxy-and-global-invariants.md) | The system simulator breaks the links with a fault proxy and checks global invariants | Accepted |
| [0036](0036-disputes-are-a-network-lifecycle-settled-as-signed-records.md) | Disputes are a network-tracked lifecycle whose money moves as settlement records | Accepted |
| [0037](0037-new-event-object-types-are-additive.md) | A new kind of object in an event is an additive change | Accepted |
| [0038](0038-kubernetes-with-kustomize-and-graceful-rolling-deploys.md) | Kubernetes with plain manifests and Kustomize, and rolling deploys that drop no request | Accepted |
| [0039](0039-metrics-scraped-traces-over-otlp-across-products.md) | Metrics are scraped by Prometheus; traces cross products as W3C trace context over OTLP | Accepted |
| [0040](0040-fx-through-per-currency-positions-at-a-quoted-rate.md) | Exchanges go through per-currency FX positions at a short-lived quoted rate | Accepted |
| [0041](0041-investing-at-quoted-prices-with-a-units-ledger.md) | Investing at quoted prices, money on the ledger, units in holdings | Accepted |
| [0042](0042-online-checkout-with-mocked-3ds-and-network-tokens.md) | Online checkout on terminal sessions, mocked 3-D Secure, saved cards as network tokens | Accepted |
| [0043](0043-processor-throughput-fewer-round-trips.md) | Processor throughput: fewer round trips, a pool sized to the database, outboxes that catch up | Accepted |
| [0044](0044-shed-load-at-the-edge-under-overload.md) | Under overload, shed authorizations at the edge and answer at once | Accepted |
| [0045](0045-stand-in-processing-with-issuer-limits-and-advices.md) | Stand-in processing within issuer limits, followed by advices the issuer must apply | Accepted |
