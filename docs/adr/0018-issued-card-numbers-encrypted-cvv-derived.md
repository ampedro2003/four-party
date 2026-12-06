# 0018: Issued card numbers are encrypted at rest; the security code is derived, never stored

- **Status:** Accepted
- **Date:** 2026-12-06
- **Scope:** Neobank

## Context

From N3 the neobank issues its own cards. Unlike funding cards (ADR 0016), the issuer must know its
cards' numbers: to show them to the cardholder and, from N4, to find the card an authorization is for.
PCI DSS lets an issuer store PANs only if they are unreadable at rest, and forbids storing the security
code (CVV) after authorization at all.

## Options

1. **Plain text with database encryption at rest.** Protects stolen disks only; anyone with SQL access
   reads every number.
2. **Application-level encryption of the PAN, plus a keyed hash for lookup; CVV derived from a key.**
   What issuers do (with an HSM holding the keys).
3. **A separate tokenization vault service.** The right shape at scale, but a whole service for one table.

## Decision

Option 2.

- `pan_ciphertext`: AES-256-GCM, a random 12-byte nonce per card prepended to the ciphertext, the card's
  id as associated data (so a ciphertext can't be moved to another row).
- `pan_hash`: HMAC-SHA256 of the PAN with a **different** key. Unique; N4 finds a card by it.
- The CVV is `HMAC-SHA256(cvv key, PAN ‖ expiry)` reduced to three digits, computed when revealing and
  (N4) when checking. Changing nothing in the row can change it, and nothing stores it.
- Three keys, 32 bytes each, base64 in configuration (`neobank.cards.pan-key`, `pan-hash-key`, `cvv-key`).
  Development has fixed values; anywhere real they come from secrets. In production they would live in
  an HSM or KMS, and the code would call it instead of `javax.crypto`.
- Decryption happens in one class (`CardSecrets`), called only by reveal (and later by nothing else:
  N4 uses the hash). The PAN is never logged; responses carrying it are `Cache-Control: no-store`.

## Consequences

- A database dump without the keys reveals no card numbers or codes.
- Key rotation needs re-encryption; not built now (one key version, recorded as a follow-up).
- Tests check the database never contains a PAN in clear text and that hash and ciphertext agree.
- The development keys in `application.yml` are public (they are in the repository); they protect nothing
  and exist so the app starts locally. Any shared environment must set its own.
- A reveal is written to the application log (user and card, never the number), not to a durable audit
  table. An audit trail of reveals is a follow-up, with the key-rotation work.
- Returning the number from a `GET` is acceptable because it needs the bearer token and is `no-store`;
  nothing (browser, proxy) keeps or prefetches it.
