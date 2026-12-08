# N5: Clearing and settlement (neobank)

The design for the neobank's fifth stage: the issuer side of C3 and C4. ADR 0030 records the
decisions; the user delegated them.

**Demo at the end of N5 (with the network, no processor yet):**
1. `pay.sh` authorizes €12.00 on a Cais card: the app shows "Pending".
2. `clear.sh <messageId> 1000`: within seconds the network delivers it. The app shows the payment
   without the badge, and a "Released: Coffee Corner +€2.00" row.
3. Close a settlement cycle on the network (C4 demo): the network pushes the report, and
   `settlement_reports` shows it `MATCHED`.

## Decisions

| Question | Decision |
|---|---|
| Model | Apply what the network checked, flag what disagrees (ADR 0030) |
| Partial capture | Clear the captured amount from the hold, release the rest as a `CARD_PAYMENT_REVERSAL` |
| Late presentment | Forced debit of the customer, the authorization keeps `REVERSED`/`EXPIRED`; on a closed account, `CARD_LOSSES_EUR` (`LATE_CLOSED`) |
| Unknown record | `UNMATCHED`, nothing posted |
| Hold expiry | 7 days, checked every minute (`neobank.clearing.*`) |
| Idempotency | Per record by `clearingId`, under the message lock; per report by `reportId`, under an advisory lock |
| Settlement booking | As reported; refused (`400`) only if the report contradicts itself |
| App | `cardPayment.status` gains `COMPLETED`; type `CARD_CLEARING` (late debit). Neobank API 1.9.0 |

## Data (V10)

- Transaction types `CARD_CLEARING`, `CARD_SETTLEMENT`; internal accounts `NETWORK_SETTLEMENT_EUR`,
  `INTERCHANGE_INCOME_EUR`, `SCHEME_FEES_EUR`, `SETTLEMENT_BANK_EUR`, `CARD_LOSSES_EUR`.
- `card_authorizations`: statuses `EXPIRED` and `CLEARED`; `cleared_amount_minor`,
  `clearing_transaction_id`, `cleared_at`. CHECKs: a release exists exactly for a released hold or a
  partial clearing; a cleared amount is between 1 and the authorized amount.
- `card_clearings`: one row per clearing record received (`FROM_HOLD`, `LATE`, `LATE_CLOSED`, `UNMATCHED`).
- `settlement_reports` and `settlement_report_lines`, with the reconciliation result.

## Invariants (new)

- 13. `NETWORK_SETTLEMENT_EUR` = the matched cleared amounts minus the gross of every settlement
  report (credited by clearing, debited by settlement, nothing else).
- 14. Every cleared authorization's `CARD_CLEARING` credits the network account with exactly the
  cleared amount and debits the hold, the customer or card losses, as its outcome says.
- 11 still holds: `CARD_HOLDS_EUR` = the `APPROVED` authorizations.

## Refunds (M3, ADR 0033)

A clearing record with `type: REFUND` (issuer.yaml 1.3.0) is applied under the authorization's lock
like a sale. It needs a cleared authorization, in its currency, with enough left to refund; then one
`CARD_REFUND` transaction moves the amount from `NETWORK_SETTLEMENT` to the customer (`REFUND`), or to
`UNAPPLIED_REFUNDS` if the account was closed since (`REFUND_CLOSED`). Anything else is `UNMATCHED`
and posts nothing. V11 adds `card_clearings.type` and `transaction_id` (the refund's posting), and
the app shows the row as a card refund (openapi.yaml 1.10.0: `CARD_REFUND`, status `REFUNDED`).

Settlement lines are signed (a refund's amount and interchange are negative): booking moves
`NETWORK_SETTLEMENT` and `INTERCHANGE_INCOME` by the signed totals, and reconciliation compares each
refund line with our refund, sign and type included. Invariant 13 counts refunds negative;
invariant 15 checks each refund's posting and that refunds never exceed the sale.

Tests (`ClearingTest`): refunds up to what was cleared, one more is `UNMATCHED`; a refund of an
uncleared payment posts nothing; a refund delivered twice is applied once; a refund for a closed
account; a report with more refunds than sales is received and matched; a refund line with the wrong
sign is refused, and one settled as a sale is mismatched.
