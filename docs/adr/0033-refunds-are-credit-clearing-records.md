# 0033: Refunds are credit clearing records, netted at settlement

- **Status:** Accepted
- **Date:** 2026-12-08
- **Scope:** Network, neobank, processor

## Context

M3 lets a merchant give money back after a payment was captured. Before capture, cancelling the
authorization already does that (a reversal releases the hold). After clearing, the cardholder has
been charged and the issuer has paid (or will pay) the network, so a reversal changes nothing
(acquirer.yaml). Real schemes move a refund the way they move a sale, in the opposite direction: the
acquirer presents a credit, the issuer credits the cardholder, and settlement nets it.

## Options

1. **Refund outside the network:** the processor pays the cardholder some other way. There is no
   other way: the processor knows only the card, and only the issuer can credit it.
2. **A new message family** (refund authorizations and refund clearing). Closer to some real schemes,
   but it doubles the network's surface for no new behaviour in this project.
3. **A clearing record of type `REFUND`**, naming the sale's authorization. It reuses clearing's
   idempotency, delivery, settlement and reconciliation.

## Decision

Option 3.

- **Network (acquirer.yaml 1.3.0, issuer.yaml 1.3.0):** a clearing record has an optional `type`,
  `SALE` (the default, what every record was until now) or `REFUND`. A refund names the sale's
  authorization by `originalMessageId`. It is accepted when that authorization has an accepted sale
  record, in the same currency, and the refunds accepted for it, this one included, total at most the
  sale's amount. Otherwise it is rejected: `NOT_CLEARED` (no sale record yet) or
  `REFUND_EXCEEDS_CLEARED`. A reversal never blocks a refund. Several partial refunds are allowed;
  `recordId` stays the idempotency key per record. The batch hash adds the type only for refunds,
  so stored answers for earlier batches still match.
- **Settlement:** a refund line's `amount` and `interchange` are negative (the money and the
  interchange flow back from issuer to acquirer); its `schemeFee` is positive (the network charges
  both members for a refund too). Totals stay plain sums of the lines, and the net formulas of
  ADR 0029 hold unchanged. Each line carries its `type`.
- **Issuer (neobank):** a refund record credits the cardholder's account from `NETWORK_SETTLEMENT`
  (the network pays us at settlement), as a `CARD_REFUND` transaction. A refund for an account closed
  since goes to `UNAPPLIED_REFUNDS` for a human. A refund that matches no cleared authorization, or
  exceeds what is left to refund, is recorded `UNMATCHED` and posts nothing.
- **Processor:** `POST /v1/payments/{id}/refunds` for a captured or settled payment whose clearing
  was not rejected, up to the captured amount less earlier refunds that did not fail. A refund waits
  until its sale is accepted by the network, then goes in the next clearing run. The merchant is
  debited from the settlement report, like every other merchant movement (ADR 0031): the full
  refunded amount, with the processor keeping its charge on the sale. A payout is the merchant's
  balance when positive; a negative balance waits for later sales.

## Consequences

- A refund takes a clearing run and a settlement cycle to reach the cardholder, as with real cards.
- The issuer can't tell a refund from its sale without `type`; old records without it are sales.
- A merchant can owe the processor money (more refunds than sales in a report). That debt is netted
  from later payouts; collecting it otherwise is left to a later stage.
