# 0016: Never store funding card numbers; keep only a provider token and display data

- **Status:** Accepted
- **Date:** 2026-12-06
- **Scope:** Neobank

## Context

From N2, users link a debit card at another bank to top up from it. Card numbers (PANs) and CVVs are
the most sensitive data a payments system handles: storing, logging or even transmitting them puts a
system in scope for PCI DSS. Real banks never let the number reach their own servers; a payment
provider's hosted field in the app sends it straight to the provider, which returns a token.

In this project the card provider is an in-process fake (ADR 0015), so the number does reach our API.

## Options

1. **Store the number encrypted.** Lets us show it again or charge without a provider; but it puts us
   fully in PCI scope and makes key management a problem we don't need.
2. **Pass the number straight to the provider, keep only its token, brand, last four digits and
   expiry.** What real systems keep. The number is in our memory for one request only.
3. **A provider-hosted field in the app** (the number never reaches our API). The right production
   design, but impossible to show honestly with an in-process fake.

## Decision

Option 2, as the closest honest equivalent of option 3.

- `POST /v1/funding-cards` validates the number (Luhn, length) and expiry, hands number, expiry and CVV
  to `CardProvider.tokenize`, and stores only the token and display data. No column for the number or
  CVV exists.
- The number and CVV are left out of the idempotency request hash (like the password at signup), never
  logged (request bodies are never logged), and never returned.
- The token is only meaningful to the provider; charges send the token, never the number.

## Consequences

- A database leak exposes no card numbers.
- A real deployment would move to option 3: the app gets a provider field, and the API receives the token
  instead of the number. The tables and charge flow stay the same.
- Tests must prove the number is nowhere in the database after linking.
