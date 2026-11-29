# processor (acquirer)

The merchant's payment provider, like Adyen or Stripe. It accepts card payments for any merchant that
uses its API and connects them to card networks. Backend in `processor/api/`, merchant dashboard and
virtual terminal as frontends (added in PR1, PR3 and PR4).

## Owns

- Merchants, merchant accounts and API keys.
- The **payments API** in `contracts/processor/`: authorize, capture, cancel, refund, with a payment
  state machine and idempotency.
- Its acquirer side of the network spec (`contracts/network/`).
- The **merchant ledger**: what each merchant is owed, fees, payouts.
- Clearing submissions, settlement intake, payouts, webhooks, dispute handling.

## Does not know

- Cardholder balances or card status: only the issuer's response code.
- That *our* neobank, network or demo merchant exist. It talks to "a network" through the network spec,
  and to "merchants" through its own API.

## Domain rules

- A payment is a state machine (for example `RECEIVED → AUTHORIZED → CAPTURED → SETTLED`, plus
  `DECLINED`, `CANCELLED`, `REFUNDED`). Every transition is recorded; illegal transitions are rejected.
- If the network times out, the outcome is **unknown**, not declined. Send a reversal, then resolve.
- Merchants see money as available only after settlement, never at authorization.

## Commands

Added in PR1.
