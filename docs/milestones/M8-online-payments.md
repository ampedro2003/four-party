# M8: Online payments

**Demo:** a shop takes an online order. The customer pays on the processor's hosted checkout with their
Cais card and its security code, confirms with their bank's code, and saves the card. The shop ships
and captures the payment. Next time the customer pays with the saved card: no number, no code. The
shop never sees a card number, and the processor keeps none: a saved card is the network's token.

## Needs

| Product | Stages |
|---|---|
| Processor | PR8: hosted checkout, mocked 3-D Secure, saved cards ([design](../design/PR8-online-payments.md), ADR 0042) |
| Network | PR8: network tokens and their vault (ADR 0042) |
| Neobank | PR8: tokenized card-not-present authorizations without a CVV (ADR 0042) |
| Demo | The till's online orders and "Ship and capture" |

## Check

`python tools/demo/m8_check.py` against the Compose demo (after the earlier checks); CI runs it in the
`m1` workflow.

## Done when

- [x] An online order opens the hosted checkout; the card is typed with its security code (ECOMMERCE).
- [x] From €30 the bank's code is asked first; a wrong code uses up an attempt; the right one pays; a
      retry of the same attempt is a replay and needs no code.
- [x] Online payments are authorized at checkout and captured once when the shop ships.
- [x] A saved card is a network token: it pays only for its shop's customer, online, through this
      processor; the issuer sees the real card, marked tokenized.
- [x] Cais holds exactly what was paid, once per payment.

## Not covered

Real 3-D Secure (directory servers, the issuer's ACS, liability shift), token updates when a card is
reissued, and vault key rotation (ADR 0042).
