# M2: Money actually moves

**Demo:** after a few tap-to-pay purchases (M1), the processor sends the day's captured payments to
the network as a clearing batch. The network checks each record against the authorization it
routed, delivers the records to the neobank, and the neobank turns each hold into a final debit:
the app's "Pending" becomes a settled payment, for a smaller amount if the merchant captured less.
The network then closes the settlement cycle: net positions, interchange and scheme fees. Both
members receive a settlement report, reconcile it line by line against their own records, and the
processor pays the merchant out, net of its fees. The merchant sees all of it in its dashboard.

## Needs

| Product | Stages |
|---|---|
| Neobank | N5 |
| Network | C3, C4 |
| Processor | PR5, PR4 |

## The flow

1. The processor batches captured, not yet cleared payments and sends them to the network
   (ADR 0028). Each record names the authorization it clears.
2. The network accepts or rejects each record against the authorization (approved, not reversed,
   not cleared before, same currency, at most the authorized amount) and queues the accepted ones
   per issuer.
3. The network delivers each issuer's records. The issuer must apply every one: it turns the hold
   into a debit, releases what was not captured, and debits the cardholder even if the hold is gone.
4. At cut-off the network closes a settlement cycle (ADR 0029): per member and currency, the gross
   amount, interchange, scheme fees and the net position. Reports go to issuers (pushed) and to
   acquirers (pulled).
5. Each member books the report and reconciles it against what it cleared. The processor pays each
   merchant its share, net of the merchant service charge.

## Done when

- [ ] A captured payment ends as a settled debit at the neobank and a payout at the processor, with
      every party's numbers agreeing (gross = net + fees, per party and overall).
- [ ] A partial capture clears the captured amount and releases the rest of the hold.
- [ ] Clearing a reversed, declined or already cleared authorization is rejected by the network.
- [ ] A clearing record that arrives after its hold expired still debits the cardholder.
- [ ] Resending a clearing batch, or delivering it twice, never clears or settles twice.
- [ ] Both members' reconciliation reports match the network's settlement report.
- [ ] The merchant dashboard shows payments, their clearing state and payouts.
