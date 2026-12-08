# M6: Disputes

**Demo:** a Cais customer disputes a card payment in the app. The card network opens a chargeback
and Cais gives the money back at once. The merchant sees the dispute in the dashboard, with a
deadline, and can't refund the payment twice; settlement takes the amount from the merchant. The
merchant sends evidence: Cais takes the money again, and settlement returns it to the merchant. The
customer asks the network to decide; the network's operator rules, and the money ends where the
ruling says. At every step each party's settlement report matches its own books.

## Needs

| Product | Stages |
|---|---|
| Network | C5: the dispute lifecycle, settled as clearing records (ADR 0036) |
| Neobank | N6: raise and track a dispute in the app ([design](../design/N6-disputes.md)) |
| Processor | PR7: answer disputes, settle them against the merchant ([design](../design/PR7-disputes.md)) |

## Check

`python tools/demo/m6_check.py` against the Compose demo (after the M1–M3 checks); CI runs it in the
`m1` workflow. Compose turns disputes on for the stub acquirer (`NETWORK_STUB_ACQUIRER_DISPUTES`).

## Done when

- [x] A dispute filed in Cais is opened by the network and credits the customer once, whatever
      retries happen between them.
- [x] The merchant sees it within seconds (dashboard, API, `dispute.created`), and what it holds of
      the payment can't be refunded.
- [x] Each step's money (chargeback, representment, arbitration) settles once on both sides, with no
      interchange or fees, and both reports match.
- [x] The merchant's representment reaches Cais, which takes the money back and shows the evidence
      and the customer's deadline; the customer can accept or escalate.
- [x] The operator's ruling closes the dispute on both sides; a merchant left owing is netted from
      later payouts.
- [x] New dispute statuses and settlement line types from the network are set aside for a human,
      never refused (contract rule, both members).
