# PR7: Disputes (processor)

The acquirer side of disputes. It builds on the network's lifecycle ([C5](C5-disputes.md), ADR 0036)
and the issuer's ([N6](N6-disputes.md)), and on settlement intake ([PR5](PR5-clearing-settlement-payouts.md))
and refunds ([PR6](PR6-webhooks-and-refunds.md)).

**Demo (M6):** a customer pays €20.00 at the till; clearing and settlement run and the merchant is
paid €19.72. In the Cais app the customer disputes it. Within seconds the dashboard's Disputes tab
shows "Needs your answer" and the merchant's endpoint gets `dispute.created`; the payment's
`disputedAmount` is €20.00 and it can't be refunded. The next settlement takes €20.00 from the
merchant (a `CHARGEBACK` line on the payout). The merchant sends evidence; the next settlement gives
it back (`REPRESENTMENT`). The customer escalates; the network's operator rules; the dispute closes
`WON` or `LOST`, and an `ARBITRATION` line takes the money again if the customer won.

## Decisions

| Question | Decision |
|---|---|
| Who owns the state | The network. We keep each dispute at the newest state it told us, by its `sequence`: an older or equal one is ignored, never applied backwards |
| How we hear of changes | Polling `GET /v1/disputes?after=<n>` every 5 s (`processor.disputes.*`), 100 a page, and once before every settlement poll, so a report's dispute lines name disputes we know. The cursor (`dispute_poll_cursor`) moves in the same transaction as the changes it covers; a poll that finds it moved stops |
| A dispute of no payment of ours | Kept (no merchant), logged as an alert, never shown to merchants; its money goes to `SUSPENSE` (`UNKNOWN_PAYMENT`) |
| Merchant answers | `POST /v1/disputes/{id}/acceptance` and `/representment`, passed to the network synchronously (the merchant is waiting). The network's answer is applied like a polled change. `409 INVALID_TRANSITION` when the network refuses, `503 NETWORK_UNAVAILABLE` when it doesn't answer. Both are naturally idempotent at the network, so the Idempotency-Key is required (contract rule) but not stored |
| Money | Only at settlement, as reported: a dispute line debits (chargeback, arbitration) or credits (representment) the merchant's account with no charge of ours. The merchant may end up owing; later payouts net it (`carriedOver`, as with refunds, ADR 0033) |
| Line checks | A dispute line pays the merchant only if its dispute is ours, the step wasn't paid before (unique index on dispute and type), and its amount is exactly the dispute's, signed by the step. Otherwise `SUSPENSE` (`UNKNOWN_DISPUTE`, `UNKNOWN_PAYMENT`, `ALREADY_SETTLED`, `AMOUNT_MISMATCH`). Non-zero interchange or fees are flagged and booked as reported |
| Unknown line types | Booked as reported to `SUSPENSE` (`UNKNOWN_TYPE`); a report is never refused for them. Every line's sign is checked by its type; an unknown type only needs a non-zero amount |
| Refunds | What disputes the merchant hasn't won hold of a payment (`payments.disputed_amount_minor`) can't be refunded: the reservation is still one conditional `UPDATE` (V6), now `refunded + disputed + amount <= captured`. The network refuses such refunds anyway (acquirer.yaml); a pending refund that meets a later dispute fails at clearing (`REFUND_EXCEEDS_CLEARED`) |
| Webhooks | `dispute.created` (first seen), `dispute.updated` (status moved), `dispute.closed`, written with the change (ADR 0034) |
| API | payments.yaml 1.5.0: `/v1/disputes` (list, get, acceptance, representment), `Payment.disputedAmount`, `Payout.disputes[]` (signed), three event types. The merchant sees `outcome` as `WON`/`LOST` and `respondBy` only while it must answer |
| Rollout | The network sends dispute lines only to acquirers that take disputes (ADR 0036); Compose turns it on for the stub acquirer (`NETWORK_STUB_ACQUIRER_DISPUTES`) now that we settle them |

## Data (V7)

- `disputes`: the network's id (unique), merchant and payment (both or neither), amount, reason,
  note, status (text: new values are kept), evidence, outcome, closed reason, `respond_by`, `sequence`.
- `dispute_poll_cursor`: one row, `next_after`.
- `payments.disputed_amount_minor`.
- `settlement_lines.type` and `dispute_id`; one subject per line; one line per dispute step.

## Concurrency and locks

- Applying a change locks the payment, then the dispute, the order settlement uses (payments, then
  refunds, then disputes), so the two never wait on each other in opposite orders.
- The network is called outside any transaction: a poll reads, then applies under the cursor lock;
  an answer is sent, then its result applied.

## Tests (`DisputeTest`, dashboard `App.test.tsx`)

Against a fake network over real HTTP whose requests are checked against acquirer.yaml: a chargeback
held from refunds and taken at settlement, then represented (same evidence again is fine, other
evidence `409`) and given back, then won; acceptance loses; arbitration for the issuer takes the
money again; a payout of sales less a chargeback; an older or repeated change is ignored (no events);
a network that doesn't answer is `503` and changes nothing; a dispute of no payment of ours goes to
`SUSPENSE`; another merchant's dispute is `404`. Every test ends with the ledger invariants: entries
sum to zero, each dispute step settled at its exact signed amount, `disputed_amount_minor` equal to
the disputes not won, no merchant left owed. The dashboard: the Disputes tab with its count, answering
with evidence and retrying with the same key after no answer, dispute lines on a payout.
