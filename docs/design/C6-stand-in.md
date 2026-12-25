# C6: Stand-in processing (network)

The design for the network's sixth stage, deferred by ADR 0023 and recorded in
[ADR 0045](../adr/0045-stand-in-processing-with-issuer-limits-and-advices.md). The user delegated the
decisions.

**Demo:** with the simulator's overlay up, `python tools/simulator/simulate.py stand_in`. A Cais customer
pays once (Cais approves); the operator sets Cais's limits (`PUT /v1/members/cais/stand-in`, €20 a
payment, €30 a day); the link to Cais fails; a €15 payment is approved by the network, a €25 one and one
past the daily limit are declined `91`; the link heals, the advices reach Cais, and Cais shows the payment
held and marked as approved by the network. Clearing and settlement then go through as usual, and every
global invariant holds.

## Decisions

| Question | Decision |
|---|---|
| Opt-in | Per issuer, by the operator on the issuer's instruction; no limits, no stand-in (the default) |
| Limits | Currency, per payment, per card per UTC day (stand-in payments only), card-not-present allowed or not |
| When | Only when the issuer gave no usable answer, never for a suspended issuer, never after the acquirer reversed |
| Which cards | Only cards the issuer itself approved in the last 30 days, not expired |
| Knowing a card | `authorizations.card_key`: HMAC of number and expiry with the network's fingerprint key |
| Concurrency | The daily check runs under an advisory lock on the card key, inside the transaction that concludes the authorization |
| Answer | `00`, the network's own six-character code, `stand_in = true`; nothing changes for the acquirer |
| Telling the issuer | `POST /v1/authorization-advices` (issuer.yaml 1.6.0) from `issuer_advice_outbox`, instead of a reversal |
| Card number | Encrypted in the outbox (token vault key, bound to the authorization), erased on delivery; CHECK-enforced |
| Issuer side | Forced hold even past the balance; `ALREADY_APPROVED`, `ALREADY_REVERSED`, `UNKNOWN_CARD` hold nothing; a decline becomes an approval; a closed account's hold comes from `CARD_LOSSES` |
| Clearing | An issuer batch isn't delivered while a stand-in payment in it has an undelivered advice |
| Metrics | `network_stand_in_total{outcome="approved|declined"}` |

## Data

- **Network (V8):** `stand_in_parameters` (one row per issuer that asked), `authorizations.card_key` and
  `stand_in` (CHECK: stand-in only on `ANSWERED 00`), an index on `(card_key, created_at)` for approvals,
  and `issuer_advice_outbox` (one per authorization, the encrypted number and what the issuer message
  needs that the authorization row doesn't keep: expiry, STAN, RRN, entry mode, merchant city and
  country).
- **Cais (V15):** `card_authorizations.stand_in`, and `card_advices`, every advice with its outcome, so a
  resent advice gets the same answer.

## Tests

- **Network (`StandInTest`):** approval within the limits with the advice retried until the issuer is
  back (and checked against issuer.yaml); each refusal (per payment, card not present, unknown card,
  daily limit to the cent) declined and reversed; card-not-present only when allowed; no stand-in without
  limits or after `DELETE`; clearing held until the advice is delivered; the operator API's answers and
  errors.
- **Cais (`AdviceTest`):** an advice for an unseen authorization holds; repeated, it holds once; after
  Cais's own approval it holds nothing more; after Cais's decline it approves past the balance and
  clearing finds the hold; a reversal first wins; a reversal after releases; an unknown card holds
  nothing; only the network may call.
- **System (`simulate.py stand_in`):** the demo above, then the global invariants.

## Left out

- **Blocked cards:** the network can't see a card Cais froze or cancelled; an issuer would send a list.
- **Balance files:** standing in against a copy of the issuer's balances (ADR 0045, option 3).
- **Stand-in for clearing or refunds:** only authorizations are stood in for.
