# M3: Merchant-ready

**Demo:** a merchant registers a webhook endpoint and gets every change to its payments as a signed
event, delivered again until its server answers. A customer returns an item: the merchant refunds
part of a settled payment from the dashboard. The refund goes through clearing to Cais, where the
app shows the money back, and settlement nets it: the merchant's next payout is smaller by the
refund, and every party's numbers still agree.

## Needs

| Product | Stages |
|---|---|
| Processor | PR6 (webhooks and refunds), PR4 (dashboard) |
| Network | refund records in C3 and C4 (ADR 0033) |
| Neobank | refunds in N5's clearing (ADR 0033) |

## Check

`python tools/demo/m3_check.py` against the Compose demo (after `m1_check.py` and `m2_check.py`); CI
runs all three in the `m1` workflow.

## Done when

- [x] A partial refund of a settled payment credits the cardholder at the neobank and is netted
      from the merchant's payout, with every party's settlement numbers agreeing.
- [x] Refunding more than was captured, or a payment that was never cleared, is refused.
- [x] The network rejects a refund with no accepted sale, or beyond what was cleared.
- [x] A merchant's webhook endpoint receives signed events for payments, refunds and payouts, and
      a failed delivery is retried with backoff until it succeeds or gives up.
- [x] The merchant dashboard refunds a payment and shows its refunds.
