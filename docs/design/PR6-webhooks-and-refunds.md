# PR6: Webhooks and refunds (processor)

The design for the processor's sixth stage. It builds on [PR5](PR5-clearing-settlement-payouts.md)
and on refund records in the network ([C3](C3-clearing.md), [C4](C4-settlement.md)) and the neobank
([N5](N5-clearing-and-settlement.md)). ADR 0033 records the refund model and ADR 0034 the webhooks.

**Demo at the end of PR6:** a merchant registers `http://host.docker.internal:9999/hooks`. A
customer pays €20.00 at the till; the receiver gets `payment.authorized` and `payment.captured`,
each signed. Clearing and settlement run; the receiver gets `payment.settled` and `payout.paid`
(€19.72). The merchant refunds €5.00 (`POST /v1/payments/{id}/refunds`): `refund.created`. The next
clearing run sends it as a `REFUND` record; the cardholder's Cais app shows €5.00 back. The next
settlement nets it: `refund.succeeded`, and the next payout is €5.00 smaller.

## Decisions

| Question | Decision |
|---|---|
| Refund model | A clearing record of type `REFUND` naming the sale's authorization (ADR 0033), `recordId` `ref-<refund>` |
| Refundable | A payment `CAPTURED` or `SETTLED` whose clearing wasn't rejected. Several refunds, totalling at most the captured amount (`422 REFUND_EXCEEDS_CAPTURE`); others `409 PAYMENT_NOT_REFUNDABLE` |
| Amount | Optional: without it, all that is left. Same currency as the payment |
| When it is sent | In the first clearing run after the sale was `ACCEPTED` there. A refund of a captured but uncleared payment waits for the sale (the network would reject it, `NOT_CLEARED`) |
| Refund status | `PENDING` → `SUCCEEDED` when a settlement report pays it, or `FAILED` when the network rejects it (the reason is kept) or refuses its batch for its content. A failed refund frees its amount |
| Idempotency | Refunds share the payment operations' key space, checked both ways: a capture key can't create a refund and a refund key can't capture |
| Who pays | The merchant, at settlement: the refund line debits the merchant's account. No charge on a refund, and the sale's charge is not returned |
| Payout | The merchant's balance when positive: this report's share less what refunds left owing before (`carriedOver`). A report whose refunds outweigh its sales makes no payout; the debt waits for later sales |
| Webhooks | A transactional outbox: the event and its deliveries are written with the change (ADR 0034) |
| Delivery | Leased claims, POST outside any transaction, any 2xx is delivered; 5 s doubling to 1 h, 12 attempts; 10 s timeout; no redirects |
| Signature | `Mooring-Signature: t=<unix>,v1=<HMAC-SHA256 hex of "t.body">`, per-endpoint `whsec_` secret shown once |
| Endpoints | At most 5 enabled; deleting disables and abandons pending deliveries; `http` accepted for development |
| Event log | `GET /v1/events` (cursor pages, newest first) and `GET /v1/events/{id}`: the delivered bytes |

## Data (V5)

- `refunds`: payment, merchant, amount, currency, `reason`, idempotency key and request fingerprint,
  `status` (`PENDING`, `SUCCEEDED`, `FAILED`), `failure_reason`, clearing fields (`clearing_status`,
  `clearing_run_id`, `clearing_id`) and settlement fields (`settlement_report_id`, `settled_at`).
  CHECKs tie each field to its status: failed only after a rejection, succeeded only once accepted.
- `settlement_lines.refund_id`: a line pays a payment or a refund, never both.
- `payouts.carried_minor`: the debt deducted from this payout (never negative).
- `webhook_endpoints` (url, secret, status, idempotency key), `webhook_events` (type, payload JSON),
  `webhook_deliveries` (status, attempts, next attempt, lease, last HTTP status and error).

## The SQL that matters

- `refundedAmount` is `sum(amount)` of the payment's refunds that have not failed, read with the
  payment. Creating a refund locks the payment row (`FOR UPDATE`) and checks the amount against
  `captured − refunded`, so two concurrent refunds can't exceed the capture.
- The clearing run takes due refunds with `status = 'PENDING' AND clearing_status IS NULL` whose
  payment's clearing is `ACCEPTED`, alongside captured payments, under the same run lock.
- Settlement locks the report's payments and refunds in id order before booking, as PR5 did for
  payments, so concurrent bookings can't deadlock.
- The delivery worker claims with `UPDATE … WHERE id IN (SELECT … FOR UPDATE SKIP LOCKED) RETURNING`,
  setting a lease, so two workers never send the same delivery at once.

## Failure cases tested

- A refund of a settled payment is cleared, settled and deducted from the next payout; its payout line
  has the refund id, a negative amount and no fee.
- A refund of an uncleared payment waits for the next run after the sale is accepted.
- Replays, a reused key (also across capture and refund), more than is left, an authorized-only
  payment, another currency.
- A refund the network rejects fails and frees its amount.
- Refunds outweighing a report's sales: the report is `PAY`, there is no payout, and the next payout
  carries the debt.
- Webhook endpoints: replay, reused key, invalid URL, the sixth endpoint, delete twice.
- Signed delivery checked with an independent HMAC; the event log serves the same bytes; paging.
- A receiver answering 500 gets exactly 12 attempts, then the delivery is `FAILED`; later events still
  go once it is back.
- A deleted endpoint gets nothing more; the event is still in the log.

Every settlement test ends with the ledger's invariants: entries sum to zero; no merchant is owed
money that wasn't paid out; every settled payment and every succeeded refund is in exactly one line;
refunds never exceed captures; the bank account moved by what the network paid and what was paid out.
