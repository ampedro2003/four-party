# M7: Full neobank

**Demo:** a Cais customer sends money to a friend, opens a US dollar account and exchanges euros to
dollars and back at a quoted rate, then buys Bitcoin and gold and sells them again, all from the app.
Every amount is exactly the one quoted, retries never move money twice, they can't close while they
hold an investment, and their card keeps paying in euros from the main account.

## Needs

| Product | Stages |
|---|---|
| Neobank | N2: money in and out, transfers between users ([design](../design/N2-money-in-and-out.md)) |
| Neobank | N7: multi-currency accounts and FX ([design](../design/N7-multi-currency-and-fx.md), ADR 0040) |
| Neobank | N8: investing at mocked prices ([design](../design/N8-investing.md), ADR 0041) |

## Check

`python tools/demo/m7_check.py` against the Compose demo (after the M1–M3 and M6 checks); CI runs it
in the `m1` workflow.

## Done when

- [x] A transfer between two Cais users moves the money once, on both sides, whatever the retries.
- [x] A customer opens accounts in USD, GBP, CHF or JPY (never a second EUR one) and exchanges between
      them at a 30-second quote: exactly the quoted amounts, through the bank's FX positions, each
      currency zero on its own.
- [x] A customer buys and sells crypto, metals and stocks at a 30-second quote: exactly the quoted
      euros through investment custody, exactly the quoted units in their holdings, which always equal
      their executed orders.
- [x] Every rounding favours the bank; amounts too small to buy back can still leave whole.
- [x] A quote is used once; a retry with the same key replays, another key is refused.
- [x] Holdings block closing; cards stay on the main (EUR) account.
