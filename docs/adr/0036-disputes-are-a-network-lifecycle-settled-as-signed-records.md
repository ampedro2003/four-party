# 0036: Disputes are a network-tracked lifecycle whose money moves as settlement records

- **Status:** Accepted
- **Date:** 2026-12-08
- **Scope:** Network, neobank, processor

## Context

M6 lets a cardholder dispute a card payment ("I never got it", "I didn't make this"). In the real
schemes the issuer files a **chargeback** with the network, which takes the money back from the
acquirer and tells it; the acquirer (for its merchant) either **accepts** or **represents** with
evidence; the issuer then accepts the representment or escalates to **arbitration**, where the
network rules. Each side has a deadline, and silence loses. Money moves with settlement, like any
other clearing record.

Until now the issuer never called the network: the network called it (authorizations, clearing,
reports). Acquirers already call the network and pull their settlement reports.

## Decision

**The network owns the dispute and its state machine.** Each member sees it through its own API:

- `OPEN` (the issuer filed a chargeback) → the acquirer **accepts** (`CLOSED`, `ISSUER_WON`) or
  **represents** with evidence (`REPRESENTED`).
- `REPRESENTED` → the issuer **accepts** (`CLOSED`, `ACQUIRER_WON`) or **escalates** (`ARBITRATION`).
- `ARBITRATION` → the network's operator **rules** for one side (`CLOSED`).
- Deadlines: the acquirer has 10 days to answer a chargeback and the issuer 10 days to answer a
  representment (`network.disputes.*-days`). A sweeper closes a lapsed dispute against the side
  that didn't answer.

**Money moves as clearing records** of three new types, settled in the next cycle like sales and
refunds, with no interchange and no scheme fees:

| Record | When | Flow | Sign at settlement |
|---|---|---|---|
| `CHARGEBACK` | filed | acquirer → issuer | negative |
| `REPRESENTMENT` | represented | issuer → acquirer | positive |
| `ARBITRATION` | ruled for the issuer | acquirer → issuer | negative |

They carry the dispute's id and no clearing batch. Report lines gain `disputeId`. The positions,
reports, reconciliation and signed-amount rules of ADR 0029 and ADR 0033 apply unchanged.

**Rollout:** dispute lines are new line types in settlement reports, and a member that can't read them
would refuse a whole report. So the operator turns disputes on per acquirer
(`PUT /v1/members/{code}/disputes`) once it can settle them; until then its sales can't be disputed
(`422 DISPUTES_NOT_SUPPORTED`). An issuer opts in by filing. The specs also say what to do with a line
of an unknown type: its sign is authoritative; book it and set it aside.

**Who can file:** the issuer of a cleared sale, for at most what was cleared less refunds and earlier
disputes. Reason codes: `FRAUD`, `NOT_RECEIVED`, `NOT_AS_DESCRIBED`, `DUPLICATE`, `CANCELLED`.

**How each side hears:**

- **Issuers call the network** for the first time (`/issuer/v1/disputes`, a new
  `contracts/network/v1/issuer-api.yaml`), with a key the network issues them, as acquirers have
  (ADR 0022 extended: an issuer may have an inbound key too). The network **pushes** representments
  and closures to the issuer (`POST /v1/dispute-updates` in `issuer.yaml`) through an outbox, and an
  issuer's settlement report waits until its dispute updates are delivered, as it waits for clearing.
- **Acquirers pull** (`GET /acquirer/v1/disputes?after=<sequence>`), as they pull settlement reports:
  every change gets a new sequence number, so a poller resumes exactly where it stopped.

**Idempotency:** the issuer names each dispute (`issuerDisputeId`, its own id, like a clearing `batchId`):
the same id and body replays, another body is `422`. Accept, represent, escalate and rule repeat
safely: the same action on a dispute already there returns it; another, or an answer after the deadline, is `409 INVALID_TRANSITION`. Change numbers are taken
under one lock held to commit, so they follow commit order and a poller never skips a change.

**At the members:** the neobank (N6) files the chargeback when the cardholder disputes in the app,
credits them provisionally, and lets them accept or escalate a representment; the processor (PR7)
debits the merchant at settlement, shows the dispute on the dashboard and lets the merchant accept or
submit evidence before the deadline.

## Consequences

- One source of truth for a dispute's state and deadlines; members can't disagree about who won.
- Disputes reuse settlement end to end; a dispute record is just a signed line.
- Issuers now hold a network key; the development bootstrap gives Cais one.
- Simplified on purpose: one representment, no pre-arbitration, no dispute fees, evidence as text.
  A chargeback doesn't move interchange back (a refund does): the issuer keeps the sale's interchange.
- Every dispute change in the network is serialised by one lock; fine at this scale, a partitioned
  sequence later if it isn't.
