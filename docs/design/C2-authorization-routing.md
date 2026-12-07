# C2: Authorization routing (network)

The design for the network's second stage. It builds on [C1](C1-network-registry.md) and on the
issuer interface (ADR 0020). The user delegated the decisions, and ADR 0023 records the one worth
defending.

**Demo at the end of C2 (no processor yet):**
1. The neobank and the network are running.
2. `tools/stub-acquirer/pay.sh <pan> <MM/YY> 350` calls the network's acquirer interface with the
   development acquirer key. The network routes by BIN to `cais`, and the answer comes back: `00`
   and an authorization code. The app shows "Pending".
3. Stop the neobank and pay again: `91` after 3 s. Start it again: the outbox delivers the reversal
   (nothing was held, so it leaves a tombstone).
4. `pay.sh … --reverse` cancels a payment: the hold is released and the app shows "Released".

## Decisions

| Question | Decision |
|---|---|
| Acquirer interface | `contracts/network/v1/acquirer.yaml`: `POST /v1/authorizations` and `POST /v1/reversals`. The same fields as the issuer interface, minus `acquirerId`, which the network takes from the key. The acquirer's `messageId` is its idempotency key |
| Acquirer authentication | `Authorization: Bearer <key>`. The SHA-256 is looked up among ACTIVE acquirers (ADR 0022). Its own filter chain for `/acquirer/**`, so operator and acquirer keys never mix |
| Paths | The acquirer interface lives under `/acquirer` (for example `/acquirer/v1/authorizations`); the operator API stays at `/v1` |
| Message ids to the issuer | `nw-<row id>`, deterministic per acquirer message (ADR 0023) |
| What the network stores | No card number: the BIN prefix it matched and the last four digits. It also stores the amount, merchant, the answer and the timings |
| Timeouts and reversals | 3 s timeout, `91`, and a reversal outbox with backoff (ADR 0023) |
| Stand-in | Follow-up (ADR 0023) |

## Data (V2)

- **`authorizations`:**
  - `id`, `acquirer_id`, `acquirer_message_id` (UNIQUE with `acquirer_id`), `request_hash`;
  - `issuer_id` (null if no route), `bin_prefix`, `last4`, `amount_minor`, `currency`, `merchant_name`, `mcc`;
  - `status`: `PENDING`, `ANSWERED` or `TIMED_OUT`;
  - `response_code`, `authorization_code`;
  - `created_at`, `answered_at`.
- **`acquirer_reversals`:** PK `(acquirer_id, original_message_id)`, `message_id`, `reason`, `received_at`.
- **`issuer_reversal_outbox`:** `id`, `authorization_id` (UNIQUE: one reversal per authorization), `reason`,
  `status` (`PENDING` or `DELIVERED`), `attempts`, `next_attempt_at`, `delivered_at`.

## Invariant

Every `TIMED_OUT` authorization, and every authorization an acquirer reversed, has exactly one
outbox row. No `DELIVERED` row ever goes back to `PENDING`.

## Changed after review

The money and contract reviews found gaps; all are fixed in the same PR:

- **A PENDING row nobody concludes** (the network dies, or anything fails between its two
  transactions) would have kept the issuer's hold forever. The outbox worker now first **sweeps**
  PENDING authorizations older than the issuer timeout plus 30 seconds: it times them out (`91`,
  guarded, so a late conclusion can't also win) and queues their reversal, in one transaction. Any
  exception while forwarding is treated as no answer, so the normal timeout path runs.
- **Card data at rest:** the network stored the routing prefix (up to 11 digits) plus the last four,
  which with the Luhn digit could rebuild a 16-digit number. It now stores only the **first six**
  digits and the last four. The request hash is now a **keyed fingerprint** (HMAC-SHA256, subkey
  derived from the secrets key) over the whole request including the full number, so it is exact but
  useless without the key.
- **CVV in "same content":** counted by presence, as the issuer does, so adding or dropping it is a
  different message (`94` from the network, not forwarded).
- **The issuer's answer is validated** before it is stored: a two-character code, an authorization
  code exactly when approved. Anything else, and an issuer `94` (the network never reuses its own
  message ids, so the outcome is unknown), counts as no answer: `91` and a reversal.
- **Outbox worker:** each reversal is sent inside its own try/catch (one broken issuer no longer
  stalls the batch), and the lease covers a whole batch at the issuer timeout.
- **Contract:** acquirer-specific schemas (message id, a minimum of one minor unit, non-blank merchant
  name, city and reason), documented timeouts and retry rules, reversal idempotency by
  `originalMessageId`, `91` for a suspended issuer, and the generic errors.
