# N6: Disputes (neobank)

The issuer side of C5 (ADR 0036). A customer disputes a completed card payment in the app; the
neobank files it with the card network, credits the customer when the network opens it, and follows
the network's updates until it closes.

**Demo (with the network and processor, M6):**
1. Pay at the till with a Cais card and let it clear (M2).
2. In the app, the payment row shows **Dispute**. Pick a reason: the row shows "Dispute sent", then
   "Disputed", and the balance is back up.
3. The merchant contests it from the dashboard (PR7): the row shows "Your answer needed", and the
   dispute shows the merchant's evidence and the deadline. "Ask the network to decide" escalates; the
   network's operator rules (`/v1/disputes/{id}/ruling`), and the row ends "Dispute won" or "lost".

## Decisions

| Question | Decision |
|---|---|
| Who owns the state | The network (ADR 0036). The neobank keeps a copy and only moves it **forward** (SUBMITTING < OPEN < REPRESENTED < ARBITRATION < CLOSED); an older update is ignored |
| Filing | `POST /v1/disputes` answers `202` with `SUBMITTING`. A worker files it with the network by our public id (`dsp_<local uuid>` as `issuerDisputeId`), so a retry after a lost answer is the same filing |
| Network down | The filing stays `SUBMITTING` and is retried with backoff; nothing is credited |
| Network refuses | `REJECTED` with the network's code; nothing credited; the payment can be disputed again (the one-live-dispute index skips `REJECTED`) |
| When the money moves | When the network says `OPEN`, not when the customer asks: we credit only what the network will settle |
| Amount | By default what is left of the payment (cleared less refunds); at most that (`422 DISPUTE_EXCEEDS_PAYMENT`) |
| Closed account | Filing refused (`NOT_DISPUTABLE`). If it closes later, a credit goes to `UNAPPLIED_REFUNDS_EUR` and a debit to `CARD_LOSSES_EUR` |
| Accept / escalate | Synchronous calls to the network (the customer is waiting); `409 INVALID_TRANSITION` if the network refuses, `503 NETWORK_UNAVAILABLE` if it doesn't answer. Both are naturally idempotent; the Idempotency-Key is required (contract rule) but not stored |
| Settlement lines | Dispute lines carry the network's `disputeId`; reconciled against the posting of that dispute and type, with zero interchange and fees. Unknown line types are booked as reported and flagged `UNKNOWN_TYPE` |
| App | A Dispute link on completed card payments; dispute screens; the payment's row shows the dispute's state |

## Money

| Step | Ledger type | Entries |
|---|---|---|
| Network opened it | `CARD_CHARGEBACK` | debit `NETWORK_SETTLEMENT_EUR`, credit customer |
| Merchant represented | `CARD_REPRESENTMENT` | debit customer (forced: may go negative), credit `NETWORK_SETTLEMENT_EUR` |
| Arbitration for us | `CARD_ARBITRATION` | debit `NETWORK_SETTLEMENT_EUR`, credit customer |

Each step posts at most once: `card_dispute_postings` has the primary key (dispute, type), written in
the same transaction as the entries. An update that jumps ahead (CLOSED, ISSUER_WON by arbitration,
before we heard of the representment) posts every missing step in order.

## Data (V12)

- `card_disputes`: status, network id (unique), rejection reason, merchant evidence, outcome, closed
  reason, `respond_by`, filing attempts and next attempt. One live dispute per authorization
  (partial unique index, `status <> 'REJECTED'`).
- `card_dispute_postings`: (dispute, type) → transaction, and whether the account was closed.
- `settlement_report_lines.dispute_id`; ledger types `CARD_CHARGEBACK`, `CARD_REPRESENTMENT`,
  `CARD_ARBITRATION`.

## Concurrency

- Creating locks the authorization, then reads what is left in a new statement (READ COMMITTED).
- The worker claims due filings with `FOR UPDATE SKIP LOCKED`; an update from the network that arrives
  before the filing's answer finds the dispute by our id and applies first; the filing's answer is then
  an older state and is ignored.
- Applying an update locks the dispute and writes with a guarded `UPDATE … AND status = ?`.

## Invariants

`LedgerInvariants` adds dispute postings to the network settlement difference and checks
`disputesNotMatchingLedger()`: every posting has its transaction, with the dispute's amount.

## Tests (`DisputeTest`, app `Disputes.test.tsx`)

A real HTTP fake network (`FakeNetwork`): credited once on OPEN; representment then arbitration won;
accepting the evidence; a refusal credits nothing and the payment can be disputed again; a network
that doesn't answer is retried; updates before the filing's answer and out of order apply once; only
what is left of a completed payment can be disputed; an unknown settlement line type. In the app: what
can be disputed, the labels, the row links, filing with the same key after a lost answer, an error, and
escalating a contested dispute.

## Reviews

The money and contract reviews agreed on these, all fixed:
- A dispute status the contract adds later kept ours and threw; now it keeps our state, posts what the
  update's fields say has moved, and alerts (`aStatusWeDontKnowKeepsOursAndStillMovesTheMoney`).
- A settlement line of an unknown type carrying `disputeId` refused the whole report; now it is booked
  and set aside as `UNKNOWN_TYPE`.
- Any 4xx rejected a dispute; now only the network's own refusals (400, 409, 422 with its problem code)
  are final. A stray 404 is retried, with an alert.
- Dispute lines are also matched by dispute and step, not only clearing id (`ALREADY_SETTLED`).
- One dispute that can't be applied no longer stalls the rest of the filing batch.

Left as known limits: a lost answer to the customer's accept leaves the dispute shown as REPRESENTED
until the network's next push (money is unaffected); a report arriving before a retried filing posts
its chargeback stays `MISMATCHED` (`NOT_RECEIVED`) though the ledger catches up.
