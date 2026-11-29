# M1: Tap to pay

**Demo:** at the demo merchant's till, pay with a card issued by the neobank. The payment goes
processor → network → neobank and back, the till shows "Approved", and the customer app shows a
"Pending" transaction within a second. If the reply is lost after the issuer approves, a reversal
releases the hold.

This milestone covers **authorization only**. No money moves between parties yet; that is M2.

## Needs

| Product | Stages |
|---|---|
| Platform | PL1, PL2 |
| Neobank | N1, N3, N4 |
| Network | C1, C2 |
| Processor | PR1, PR2, PR3 |
| Demo merchant | D1 |

## The flow

1. The till sends a payment request to the processor (merchant API key, amount, card data).
2. The processor validates it, records the payment, and sends an authorization request to the network.
3. The network looks up the card's BIN, finds the issuing member, and forwards the request.
4. The neobank checks the card (status, limits, merchant category), checks the available balance,
   places a hold, and replies with a response code.
5. The reply travels back; the till shows the result; the app shows the pending transaction.

## Done when

- [ ] The happy path works end to end with all products running in Compose.
- [ ] Decline paths work: insufficient funds (`51`), frozen card, limit exceeded.
- [ ] A lost reply after approval ends with the hold released, not with money stuck.
- [ ] Retrying the same request (same idempotency key) never creates a second hold.
- [ ] Each product still passes its own tests with the others replaced by stubs.
