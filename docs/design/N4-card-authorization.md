# N4: Card authorization (neobank, issuer side)

The design for the neobank's fourth stage. It builds on [N3](N3-cards.md). The user delegated the
design decisions (working autonomously). Each one is recorded here, and the ones worth defending have
ADRs: 0019 (holds in the ledger), 0020 (the network message format) and 0021 (how the network
authenticates).

**Demo at the end of N4 (stubs for the others):**
1. A stub network (`tools/stub-network/authorize.sh`, or the e2e test) sends an authorization for a
   neobank card. It is approved with `00` and an authorization code.
2. The app's Home shows "Coffee Corner −€3.50 · Pending" within a second, and the balance has dropped.
3. A frozen card, a blocked category, a limit and an empty balance each give their decline code.
4. A reversal (sent after the "network" lost the reply) releases the hold. The money is back and the
   row shows "Released".

## Decisions

| Question | Decision |
|---|---|
| How the hold is kept | A ledger posting, customer → `CARD_HOLDS_EUR` (ADR 0019). The guarded debit is the balance check |
| Message format | JSON over HTTP with ISO 8583 meaning (ADR 0020). The spec is `contracts/network/v1/issuer.yaml` |
| Who may call | Only the network: `Authorization: Bearer` with the network's key, compared in constant time, in its own filter chain (ADR 0021) |
| Idempotency | `messageId`. A replay returns the stored answer, and the same id with different content returns `94`. No `Idempotency-Key` header: this is the network's protocol, not our public API |
| Reversal before its authorization | Recorded as a tombstone. The late authorization is declined (`05`) and places no hold |
| Partial reversals and incremental authorizations | Not in N4 (N5 handles amounts at clearing). A reversal releases the whole hold |
| Hold expiry | N5 (with clearing) |
| Card-not-present | Entry mode `ECOMMERCE` needs the CVV, and the `ONLINE` category block declines it. `CHIP` and `CONTACTLESS` carry no CVV |
| Currency | Only the account's currency (EUR). Anything else is `57`. FX is N7 |
| "Live" Pending in the app | Home refetches transactions every second while the page is visible (React Query pauses in the background). At this scale it is simpler than SSE, and server push is the follow-up if it ever matters |

## Checks, in order

The first failing check decides the code. Every message is stored, approved or not.

1. Same `messageId` seen before: return the stored answer (`94` if the content differs).
2. A reversal for this `messageId` already arrived: `05`.
3. No card with this number's hash: `14`.
4. Expiry in the message differs from the card's: `14`. The card has expired: `54`.
5. CVV present and wrong, or absent on `ECOMMERCE`: `82`.
6. Card `CANCELLED`, or the user or account not active: `05`.
7. Card `FROZEN`: `62`.
8. Currency not the account's: `57`.
9. The merchant's category group is blocked, or `ONLINE` is blocked and the entry mode is `ECOMMERCE`:
   `57`.
10. Amount above the per-payment limit, or today's spend (Europe/Lisbon day: what is still held plus
    what cleared, at the cleared amount; released payments don't count) plus this amount above the
    daily limit: `61`.
11. Guarded debit fails: `51`.
12. Approve: post `CARD_PAYMENT`, return `00` with a 6-character authorization code.

Concurrency:
- A transaction-scoped advisory lock on the `messageId` serializes an authorization with its own
  reversal and with a duplicate of itself.
- The card row is locked (`FOR NO KEY UPDATE`), so two payments on one card can't both fit under the
  daily limit.
- The balance is protected by the guarded debit, whatever else is debiting it.

## Data

### `card_authorizations`

One row per authorization message, approved or not:
- `message_id` (unique), `stan`, `rrn`, `acquirer_id`;
- `card_id` and `account_id` (null if the card is unknown);
- `amount_minor`, `currency`;
- `mcc`, the merchant's `name`, `city` and `country`, `entry_mode`;
- `request_hash`, a SHA-256 of the canonical content, for spotting a replay with different content;
- `response_code`, `authorization_code`;
- `status`: `APPROVED`, `DECLINED` or `REVERSED`;
- `hold_transaction_id`, `release_transaction_id`;
- `created_at`, `reversed_at`.

CHECKs: an approved row has a hold and a code; a reversed row also has a release.

### `card_reversals`

One row per reversed authorization: `original_message_id` (PK), `message_id`, `reason`, `received_at`.
It is inserted `ON CONFLICT DO NOTHING`, so repeats are harmless.

## API

Network-facing (`contracts/network/v1/issuer.yaml`, served by the neobank under `/network/v1`):

| Method and path | Response |
|---|---|
| `POST /network/v1/authorizations` | `200` `{messageId, responseCode, authorizationCode?, issuerReference}` |
| `POST /network/v1/reversals` | `200` `{messageId, responseCode: "00"}`, always, once recorded |

Neobank public API (contract 1.8.0, additive):
- `Transaction.type` gains `CARD_PAYMENT` and `CARD_PAYMENT_REVERSAL`.
- `Transaction.cardPayment` gains `{cardId, last4, merchantCategory, status: PENDING | RELEASED}`.
- The description is the merchant's name, or "Released: <merchant>" on the reversal.

## Invariants (new)

- 11: `CARD_HOLDS_EUR` balance = the sum of `APPROVED` authorizations.
- 12: every `APPROVED` or `REVERSED` authorization has exactly one hold transaction for its amount. Every
  `REVERSED` one has a release for the same amount.

## PRs

1. Backend: ADRs 0019–0021, the network issuer spec, V9, the authorization package, contract 1.8.0
   and a stub-network script.
2. App: card payments in Activity ("Pending", "Released", the card's last four digits) and Home
   refreshing every second.
