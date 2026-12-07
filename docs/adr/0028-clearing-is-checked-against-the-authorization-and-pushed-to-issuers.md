# 0028: Clearing records are checked against the authorization and pushed to issuers through an outbox

- **Status:** Accepted
- **Date:** 2026-12-07
- **Scope:** Network

## Context

Authorization (C2) only reserves money. Clearing is how an acquirer says "this payment happened, for
this amount": the presentment. In real networks acquirers send clearing files once or a few times a
day, the network checks and splits them per issuer, and each issuer must apply its records. Our
network never stores card numbers, and the issuer only knows a payment by the message id the network
gave it at authorization. Clearing can be sent twice (a lost reply, a retry), can race a reversal of
the same authorization, and the issuer can be down when the network wants to deliver.

## Options

1. **Pass-through:** the network forwards whatever the acquirer sends, and issuers sort it out. The
   issuer then has to match records it may not recognise, and a reversed or declined authorization
   could still be cleared.
2. **Check against the authorization the network routed.** Every record names the acquirer's
   authorization `messageId`. The network accepts it only if that authorization was approved, was not
   reversed, has not been cleared, has the same currency and at least the cleared amount. It stores
   the accepted records and delivers them per issuer, under the `nw-…` message id the issuer already
   knows.
3. **Issuers pull** their records from the network. That needs a second credential direction (issuers
   calling the network), which ADR 0021 doesn't have.

## Decision

Option 2, pushed to issuers.

- **Acquirer → network:** `POST /acquirer/v1/clearing-batches` with the acquirer's `batchId` (its
  idempotency key, like `messageId` for authorizations) and 1–500 records. The answer is synchronous,
  per record: `ACCEPTED` with the network's clearing id, or `REJECTED` with a reason. The same
  `batchId` with the same content returns the stored answer; with different content it is
  `422 BATCH_ID_REUSED`.
- **One presentment per authorization**, for at most the authorized amount (a partial capture clears
  less; the issuer releases the rest). Multi-capture and incremental authorizations are not in scope.
- **Serialized with reversals:** each record takes the same per-message lock as the authorization and
  its reversal. A reversal that arrives after clearing is recorded and answered `00` but not
  forwarded: after clearing, giving money back is a refund (PR6).
- **Network → issuer:** in the transaction that accepts records, the network creates one issuer batch
  per issuer touched, and an outbox worker delivers it (`POST /network/v1/clearing-batches`) with
  backoff until the issuer answers `200`. The issuer batch id is the idempotency key. Issuers must
  apply every record: the network has already checked it, and an issuer that disagrees disputes it
  later (N6, C5). An HTTP error means "not applied, send again".

## Consequences

- Issuers never see clearing for a payment they declined or that was reversed, and duplicates are
  stopped at the network. Each issuer still applies records idempotently (by record id).
- A late presentment (after the issuer's hold expired) is still valid. The issuer must debit the
  cardholder anyway, even if that takes the balance below zero (ADR 0010).
- **Rollout:** issuers implement the clearing operation before acquirers start clearing (the neobank
  in N5, within milestone M2). Until then batches wait at the network; after ten failed attempts each
  failure is logged as an alert.
- Settlement (ADR 0029) runs on stored, accepted records, so it never depends on delivery timing, but
  an issuer's report is only sent after all of its clearing for that cycle was delivered.
