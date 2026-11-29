# 0001: Build a four-party card ecosystem

- **Status:** Accepted
- **Date:** 2026-11-29
- **Scope:** Platform

## Context

The goal is a portfolio project that shows end-to-end fintech engineering to companies such as
Adyen, Stripe, Revolut, Wise and Monzo. It must cover the hard problems of the domain (holds,
idempotency, timeouts, reconciliation, settlement) and include a consumer-grade frontend. Everything
external is mocked; nothing is meant to be sold.

## Options

1. **A neobank** (Revolut/Uphold style): accounts, cards, FX, investing. Strong consumer UX story, but
   it only covers the issuer side.
2. **A payment processor** (Adyen/Stripe style): merchants, payments API, settlement, payouts. Close
   match for payments roles, but no consumer product.
3. **Both, joined by a card network simulator.** The four-party model: cardholder, issuer, network,
   acquirer (plus the merchant). A card issued by our neobank is tapped at a merchant using our
   processor, and the payment travels the full lifecycle.

## Decision

Option 3. Build the issuer (neobank), the card network, the acquirer (processor) and a tiny demo
merchant.

## Consequences

- The project covers both sides of a card payment, and the failures *between* parties (lost replies,
  reversals, mismatched clearing, reconciliation) are where most of the interesting work is.
- Scope is large, so it is delivered in stages that each demo on their own (see the
  [roadmap](../ROADMAP.md)). Milestone M1 (tap to pay) is the first target.
- Options 1 and 2 remain reachable: each side can later grow into the full product.
