# M4: Things go wrong

**Demo:** the whole system runs with a fault proxy between the products. Replies are lost after the
other side acted, messages arrive twice, the issuer is slow, refuses, or is stopped outright, and
twenty payments go through at once while a fifth of all messages misbehave. Afterwards, every
customer's balance, every ledger and every settlement still agree, to the cent.

## Needs

| Product | Stages |
|---|---|
| Platform | PL3 (system simulator) |

## Check

Start the stack with the overlay, then run the simulator; CI runs it in `simulator.yml`.

    docker compose -p four-party-demo -f platform/compose/compose.yaml -f platform/compose/simulator.yaml --profile demo up -d --build --wait
    python tools/simulator/simulate.py

## Done when

- [x] A lost reply on either link (network → processor, Cais → network) leaves no hold behind.
- [x] Doubled authorizations, reversals and clearing deliveries take effect once.
- [x] A slow, failing or stopped issuer declines payments, and clearing sent meanwhile arrives.
- [x] A lost clearing answer is healed by resending the same batch.
- [x] Concurrent payments under random faults leave only captured money held.
- [x] After settling, the global invariants hold: ledgers balance, balances equal captures, every
      payment cleared once on each side, every report matched, the network's positions add up.
