# C3: Clearing (network)

The design for the network's third stage. It builds on [C2](C2-authorization-routing.md); ADR 0028
records the model. The user delegated the decisions.

**Demo at the end of C3 (no processor yet):**
1. The neobank and the network are running. `tools/stub-acquirer/pay.sh` authorizes €12.00.
2. `tools/stub-acquirer/clear.sh <messageId> 1000` sends a one-record clearing batch for €10.00:
   `ACCEPTED`, with a clearing id.
3. The network's worker delivers it to `cais`. (Until N5, the neobank answers it with `404`; the
   network logs it and keeps retrying. The network's own tests use a fake issuer.)
4. Clearing the same authorization again is `REJECTED` (`ALREADY_CLEARED`); clearing a reversed one is
   `REJECTED` (`REVERSED`).

## Decisions

| Question | Decision |
|---|---|
| Model | Checked against the authorization, pushed per issuer (ADR 0028) |
| Batch size | 1–500 records. Larger days are several batches |
| Idempotency | `batchId` per acquirer. Same content → the stored answer; different → `422 BATCH_ID_REUSED`. "Same content" is a SHA-256 over the canonical records |
| Record ids | The acquirer's `recordId` is unique per acquirer among accepted records: once accepted, the same id is `REJECTED` `DUPLICATE_RECORD` (with the original `clearingId`) later in the batch or in any later batch |
| Concurrency | Batches of one acquirer are serialized by an advisory lock. Each record locks its authorization's row (`FOR UPDATE`), and a reversal locks the same row before checking whether it was cleared, so the two can't interleave. Row locks, not one advisory lock per record, so a 500-record batch doesn't fill Postgres's shared lock table |
| Reversal after clearing | Recorded, answered `00`, not forwarded (ADR 0028) |
| Delivery | `issuer_clearing_batches` outbox: one row per issuer per acquirer batch, claimed with a lease, retried with backoff 1 s … 60 s |
| Issuer's answer | `200` with the same `batchId` means applied. Anything else: retry |

### Rejection reasons

| Reason | When |
|---|---|
| `UNKNOWN_AUTHORIZATION` | No authorization with this `originalMessageId` from this acquirer |
| `NOT_APPROVED` | Declined, timed out, or still pending |
| `REVERSED` | The acquirer reversed it |
| `ALREADY_CLEARED` | Another record already cleared it |
| `DUPLICATE_RECORD` | This `recordId` was already accepted |
| `CURRENCY_MISMATCH` | Not the authorization's currency |
| `AMOUNT_EXCEEDS_AUTHORIZATION` | More than the authorized amount |

## Data (V3)

- **`clearing_batches`:** `id`, `acquirer_id`, `acquirer_batch_id` (UNIQUE with the acquirer),
  `request_hash`, `response` (jsonb, the stored answer), `received_at`.
- **`issuer_clearing_batches`:** `id`, `issuer_id`, `clearing_batch_id`, `status` (`PENDING` or
  `DELIVERED`), `attempts`, `next_attempt_at`, `created_at`, `delivered_at`.
- **`clearing_records`** (accepted only): `id`, `clearing_batch_id`, `issuer_batch_id`,
  `authorization_id` (UNIQUE: one presentment per authorization), `acquirer_id`, `acquirer_record_id`
  (UNIQUE with the acquirer), `issuer_id`, `amount_minor`, `currency`, `created_at`. CHECK: amount
  positive.

## Changed after review

- Outbox updates (`delivered`, `retryAt`) are fenced by the claim's attempt number, here and in the
  reversal outbox: a worker whose lease lapsed can't cut short the lease of the worker that took over.
- Per-record advisory locks became row locks (see Concurrency). The lock is taken in its own statement
  and the authorization read in the next: a `SELECT … FOR UPDATE` that waits still evaluates its
  subqueries in the snapshot from before the wait, which the race test caught missing a reversal.
- `DUPLICATE_RECORD` returns the original `clearingId`, and only accepted records count as duplicates.
- Timestamps sent to issuers have exactly three fractional digits (conventions §3).
- The contracts state the timeouts, the retry rules, the rollout order, and that a reversal after
  clearing changes nothing. Tests check the bodies sent to issuers against `issuer.yaml`, and cover
  concurrent clearing of one authorization and clearing racing a reversal.

## Invariants

- Every accepted record's authorization was approved (`00`), not reversed, in the same currency, for
  at least the cleared amount.
- Every accepted record belongs to exactly one issuer batch, of its own issuer.
- No `DELIVERED` issuer batch goes back to `PENDING`.

## APIs

- **Acquirer interface 1.1.0:** `POST /acquirer/v1/clearing-batches`.
- **Issuer interface 1.1.0:** `POST /network/v1/clearing-batches`, which every issuer must implement.

## Refunds (M3, ADR 0033)

A record may be a `REFUND` (acquirer.yaml 1.3.0). It names the sale's authorization and is accepted
when that authorization has an accepted sale record, in its currency, and the refunds for it, this one
included, total at most the sale; otherwise `NOT_CLEARED` or `REFUND_EXCEEDS_CLEARED`. V5 adds
`clearing_records.type` and makes "one record per authorization" one *sale* per authorization (a
partial unique index). The batch hash adds `|REFUND` to refund lines only, so batches stored before
V5 keep their hash. Refunds are delivered to the issuer like sales, with `type: REFUND`.
Tests (`ClearingTest`): partial refunds up to the sale, after a reversal; refusals; a resent refund
batch gets its stored answer, and the same batch id as a sale is `422`.
