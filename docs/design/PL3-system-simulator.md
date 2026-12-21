# PL3: System simulator

The design for the platform's third stage, and all of milestone [M4](../milestones/M4-things-go-wrong.md).
ADR 0035 records the approach. The user delegated the decisions.

**Demo at the end of PL3:** start the stack with the simulator overlay and run
`python tools/simulator/simulate.py`. It loses, doubles, delays and refuses messages between the
products, stops Cais mid-run, and fires concurrent payments while a fifth of all messages go wrong.
Then it settles everything and shows that every euro is accounted for in all three products.

## Decisions

| Question | Decision |
|---|---|
| Where faults happen | An HTTP proxy on the processor → network and network → Cais links (`tools/simulator/faults.py`) |
| How it is wired | A Compose overlay (`platform/compose/simulator.yaml`); Cais's endpoint re-pointed through the operator API |
| Fault kinds | `drop_request`, `drop_reply`, `duplicate`, `delay`, `error`; per rule a count and a chance |
| A dead service | `docker compose stop neobank`, then `start` |
| What is checked | Each scenario's own promises, then global invariants over what the run did |
| How totals are read | The public APIs where they exist; read-only SQL for the rest |
| CI | `simulator.yml`, its own Compose project, on changes to any product, contract, Compose or the tools |

## Scenarios

| Scenario | Fault | Promise |
|---|---|---|
| `lost_authorization_reply` | network → processor reply dropped, and again on the resend | the payment is `FAILED`; the processor's reversal releases Cais's hold |
| `authorization_reply_lost_once` | network → processor reply dropped once | the processor's resend gets the same approval; the money is held once |
| `issuer_down` | Cais answers 503 | `DECLINED`, `ISSUER_UNAVAILABLE`; nothing held |
| `lost_issuer_reply` | Cais's reply dropped | not approved; the network's reversal releases the hold |
| `slow_issuer` | Cais answers after 4 s (timeout 3 s) | not approved; the late hold is reversed |
| `duplicated_messages` | authorizations and reversals doubled on both links | one hold; a doubled reversal releases it once |
| `lost_clearing_answer` | the clearing answer dropped, and again on the resend | the same batch is resent and answered; cleared once |
| `issuer_clearing_outage` | Cais refuses clearing twice, then gets each delivery twice | the outbox retries; applied once |
| `dead_issuer` | Cais stopped | payments declined; clearing sent meanwhile arrives once it is back |
| `storm` | 4 customers × 5 concurrent payments; 10% of messages dropped and 10% doubled on every link | every payment answered; only captured ones stay held |

## Global invariants

After every scenario, everything is cleared and settled (a clearing run, a settlement cycle, both
members' report polls). Then:

1. Cais's and the processor's ledgers balance (`sum(amount_minor) = 0`).
2. No customer of the run has an `APPROVED` (open) card authorization at Cais.
3. Each customer's balance is €100.00 less exactly what the processor captured from them.
4. Every payment the run captured has one `SALE` clearing record at the network and one at Cais
   (matched through the network's authorization id, `nw-…`), and is `SETTLED`.
5. Every settlement report since the run started is `MATCHED` at both members.
6. For every cycle since the run started, the sum of the network's signed positions plus its fees
   is zero (issuers pay what acquirers receive plus the fees).

## What it found

Nothing new in the products: every scenario held on the first full run. Building it showed two
facts now written down: Cais knows a payment by the network's authorization id (`nw-<id>`), not the
processor's message id; and the network's positions are signed from its own side (an issuer's net
is negative).
