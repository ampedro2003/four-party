# PR8: Online payments (processor, network, issuer)

A shopper pays a web shop on the processor's hosted checkout. It takes the card with its security
code, asks for the bank's code from €30 (mocked 3-D Secure), and can save the card for next time as
a **network token**. Decisions: [ADR 0042](../adr/0042-online-checkout-with-mocked-3ds-and-network-tokens.md).
It builds on terminal sessions ([PR3](PR3-virtual-terminal.md), ADR 0026), payments
([PR2](PR2-processor-payments.md)) and routing ([C2](C2-authorization-routing.md)).

**Demo (M8):**
1. At the till, pick **Online order** and check out €45.00. The checkout opens.
2. Type a Cais card with its security code, tick "Save this card", and pay. The bank asks for a code;
   `123456` approves it.
3. The till shows "Paid · Authorized". **Ship and capture** charges it.
4. A second online order offers "Card ••1234". It pays with the saved card: no number, no code.
   Cais shows both payments.

## Decisions

| Question | Decision |
|---|---|
| Where checkout lives | On terminal sessions, `channel: ONLINE`. Same page, same attempt and replay rules, same merchant integration as the till |
| What an online attempt carries | `entryMode: ECOMMERCE` and the CVV, or `savedCardId`. In person: CHIP/CONTACTLESS only. Mismatches are `400 VALIDATION_FAILED`, nothing sent |
| Capture | Online payments stay `AUTHORIZED`; the merchant captures when it ships. In person, captured at once (ADR 0031) |
| 3-D Secure | Mocked at the processor, stateless: from €30, no code → `422 AUTHENTICATION_REQUIRED`, nothing changes; the page resends the same attempt with `challengeCode`. Wrong → `422 AUTHENTICATION_FAILED` and one attempt used. A replay needs no code |
| What the payment records | `authentication`: `FRICTIONLESS` or `CHALLENGED`; absent for in-person and API payments (a CHECK keeps it to ECOMMERCE) |
| Saving a card | Only online, for a session with a `customerRef`, with a typed card, and only if approved. The token is provisioned after the payment, outside any transaction (`requestId = pay-<paymentId>`). No answer: the payment stands, nothing saved; the attempt's replay tries again |
| What is stored | Processor: the token's id and number, last four, expiry, the payment that saved it. Network: the card number AES-256-GCM encrypted, the acquirer's id as associated data |
| Who may pay with a token | Network: its acquirer only, card-not-present, with its expiry, while active; else `14`. Processor: the session's merchant and customer only. A token typed in as a card number is refused everywhere (it is bound to the processor, not a merchant) |
| Issuer | `tokenized: true` lets a card-not-present authorization omit the CVV. A CVV that is sent is still checked |
| Deleting | Merchant `DELETE /v1/saved-cards/{id}`: the network's token first (`503 NETWORK_UNAVAILABLE` and nothing changes if it doesn't answer), then the row. Repeating answers the same |
| API | acquirer.yaml and issuer.yaml 1.5.0, payments.yaml 1.6.0, terminal.yaml 1.1.0: all additive (`check-breaking.sh`) |

## Data

- **Network V7:**
  - `network_tokens`: acquirer, request id and hash (unique per acquirer), token (unique, `499999…`), the encrypted card number, BIN and last four, expiry, status, timestamps.
  - `authorizations.tokenized`.
- **Processor V9:**
  - `terminal_sessions.channel` (CHECK) and `customer_ref` (online only, CHECK).
  - `payments.authentication` (CHECKs).
  - `saved_cards`: merchant, customer, network token id (unique), token, last four, expiry, saving payment (unique), status.

## Concurrency and idempotency

- **Provisioning** at the network takes an advisory lock on (acquirer, request id), then looks the request up: the same request again returns the same token (`200`); another card under that id is `422 TOKEN_REQUEST_REUSED`.
- **Saving** at the processor inserts `ON CONFLICT (payment_id) DO NOTHING`, so two saves of one payment make one card.
- **A wrong code** counts with one guarded `UPDATE` (`status = 'OPEN' AND expires_at > now`). If it matches nothing, the session's real state is the answer (`SESSION_CLOSED`, `SESSION_BUSY`, ...).
- **A replay** after the network answered skips the challenge, so a lost reply never asks for the code again.
- **Fingerprints and hashes** add a part only in the new cases (`authentication`, `ONLINE`, `tokenized`), so existing keys still replay.

## Tests

- **Network `TokenTest`:**
  - a token is the network's number ending in the card's last four;
  - the card is never stored in clear;
  - one card per request id;
  - only routable, unexpired real cards are tokenized;
  - paying with a token reaches the issuer as the real card, `tokenized`, no CVV;
  - a token pays only for its acquirer, online, until deleted.
- **Issuer `AuthorizationTest`:**
  - a tokenized payment needs no CVV;
  - a wrong CVV still declines;
  - the flag is part of the message.
- **Processor `CheckoutTest`:**
  - frictionless under €30, and only authorized;
  - the challenge, a wrong code, the right code, then a replay without a code;
  - five wrong codes close the session;
  - each channel takes only its own way to pay;
  - a typed token is refused, including through `/v1/payments`;
  - the saved card flow, end to end: save, pay with it, other customers and merchants can't, delete;
  - the network down while saving, then the replay saves.
- **Terminal page:** the code step resends the same key; saved cards pay by id.
- **Till:** online order; ship and capture once; the proxy allows capture only.

## Reviews

**Money review.** No double charge, duplicate capture or lost capture, and no way to pay with another
merchant's, customer's or acquirer's token. Fixed:

- **Must fix:**
  - **Problem:** a retry rechecked the saved card before replaying. A lost reply plus a deleted card
    told a charged customer the payment had failed.
  - **Fix:** the attempt's earlier payment, if any, is found first. A replay is rebuilt from it: the
    saved card regardless of its status, and the `authentication` it was made with, so a changed
    threshold doesn't break it either.
- **Should fix:**
  - **Problem:** the network re-resolved a token on every resend. A token deleted while its
    authorization was in flight would have been forwarded to the issuer as a number.
  - **Fix:** a resend of a message already received resolves the token as it was (still only for its
    own acquirer).
- **`saveCard`** is now part of the attempt (in the payment fingerprint): a retry can't save a card
  the first try didn't ask to.
- **A failure while saving** is logged, never an error on an approved payment.
- **Saving** works for any approved payment (`CAPTURED` too), so a retry after the shop shipped still
  saves.
- **BIN registration** refuses prefixes overlapping `499999`.
- **The attempt limit** is one constant.

**Contract review.** Compatible (additive). Fixed:

- Deleting a token the network no longer has (`404`) counts as deleted, so a saved card can't get
  stuck undeletable.
- The issuer rollout of `tokenized` is documented, like a new `entryMode`. The CVV descriptions name
  the token exception.
- `challengeCode` and the Idempotency-Key are documented: same key after either error, the code isn't
  part of the request, neither error stores the key.
- Token numbers are refused as card numbers, documented, and the check matches the network's
  (16 digits).
- The token range is reserved in the registry (operator.yaml 1.3.0).
- Exact `ntk_`/`sc_` id patterns. `requestId` uses `AcquirerMessageId`.
- Expiry mismatch (`14`), replay as `200`, and retry guidance documented for tokens.
- The threshold is described as minor units of the session's currency.
- `channel` is an enum in terminal.yaml. The till's ship step names the payment's status.
- Saved cards: at most 50 per customer listed, documented (no paging).
