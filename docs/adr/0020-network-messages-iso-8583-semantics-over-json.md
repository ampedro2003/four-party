# 0020: Network messages carry ISO 8583 meaning over JSON and HTTP

- **Status:** Accepted
- **Date:** 2026-12-06
- **Scope:** Network (spec), Neobank, Processor

## Context

Real card networks exchange ISO 8583 messages: binary bitmaps over long-lived TCP connections, with
fields such as the STAN, the RRN, the MCC and two-digit response codes. N4 needs the issuer side of
the network spec now, before the network product exists (C1), so that the neobank can be built and
tested against it with a stub network. The project is about the domain, not about binary parsing.

## Options

1. **Real ISO 8583** (for example jPOS). Authentic, but most of the effort would go into bitmaps and
   field packing, and nothing else in the project speaks it.
2. **JSON over HTTP with ISO 8583 semantics.** Message types (authorization, reversal), the identifiers
   (`stan`, `rrn`, a unique `messageId`), the MCC, the entry mode and the standard response codes are
   kept. Only the encoding differs.
3. **A free-form JSON API.** Simple, but it loses the shared vocabulary that makes the domain
   recognisable.

## Decision

Option 2. The network owns `contracts/network/v1/`:

- `issuer.yaml`: what every issuer must implement. `POST /authorizations` and `POST /reversals`.
- (C2) `acquirer.yaml`: what acquirers may call.

Rules of the spec:

- **`messageId` is the idempotency key.** It is unique per message from the network. A repeated
  `messageId` with the same content returns the original answer. With different content the issuer
  answers response code `94` (duplicate transmission).
- **A reversal names the authorization's `messageId`**, may arrive before that authorization (if the
  network timed out), and may repeat. The issuer records it either way. An authorization that arrives
  after its reversal is declined.
- **HTTP 200 carries every business answer**, approvals and declines alike, as a `responseCode`. HTTP
  errors mean the message was not processed (malformed, unauthenticated, or the issuer failed). The
  network treats them like a timeout.
- Response codes used: `00` approved, `05` do not honour, `14` invalid card number, `51` insufficient
  funds, `54` expired card, `57` not permitted to the cardholder, `61` exceeds the amount limit, `62`
  restricted card, `82` wrong security code, `94` duplicate transmission. An issuer that
  can't decide answers with an HTTP error rather than a code, so the network's timeout path (reversal)
  applies.

This was authored in N4 on the network's behalf. From C1 the network product owns it like any spec
(contract-change skill).

## Consequences

- The neobank and the processor can each be tested against the spec with a stub network.
- Moving to real ISO 8583 later would only change the network's edge adapters; the meaning stays.
