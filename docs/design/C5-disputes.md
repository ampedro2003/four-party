# C5: Disputes (network)

The design for the network's fifth stage, the network's part of milestone M6. ADR 0036 records the
model. The user delegated the decisions.

**Demo at the end of C5 (before N6 and PR7):** with the issuer key the bootstrap gives `cais`
(`dev-cais-network-key-change-me`), `POST /issuer/v1/disputes` files a chargeback on a cleared sale;
the stub acquirer sees it with `GET /acquirer/v1/disputes?after=0`, represents it, Cais escalates, and
the operator rules with `POST /v1/disputes/{id}/ruling`. The next settlement cycle carries the
`CHARGEBACK`, `REPRESENTMENT` and `ARBITRATION` lines with no fees.

## Decisions

| Question | Decision |
|---|---|
| Who owns the state | The network (ADR 0036); members see it through their own interfaces |
| States | `OPEN` → `REPRESENTED` → `ARBITRATION` → `CLOSED`; `CLOSED` straight from `OPEN` or `REPRESENTED` too |
| Deadlines | 10 days for the acquirer, then 10 for the issuer (`network.disputes.*-days`); a sweeper every minute closes lapsed disputes against the late side |
| Money | Clearing records `CHARGEBACK` (−), `REPRESENTMENT` (+), `ARBITRATION` (−, only when ruled for the issuer), no batch, no interchange, no fees, settled in the next cycle |
| How much | At most the sale less refunds and earlier disputes; and a refund at most the sale less refunds and disputes the acquirer hasn't won |
| Issuer calls | `/issuer/v1/disputes` (new `issuer-api.yaml`), with an inbound key the network issues (key rotation now works for issuers) |
| Issuer hears | `POST /v1/dispute-updates` (issuer.yaml 1.4.0) from an outbox, for representments and closures it didn't make; its settlement report waits for them |
| Acquirer hears | Polls `GET /acquirer/v1/disputes?after=<sequence>`: every change takes `nextval('dispute_changes')` |
| Idempotency | Filing by the issuer's `issuerDisputeId` (same body replays, another is 422); transitions repeat safely, conflicting or late ones are 409 |
| Rollout guard | Per acquirer, `disputes_enabled` (operator `PUT`/`DELETE /v1/members/{code}/disputes`); filing on another acquirer's sale is `422 DISPUTES_NOT_SUPPORTED`. The bootstrap stub acquirer gets it from `NETWORK_STUB_ACQUIRER_DISPUTES` |
| Ids | `dsp_` disputes, `dsu_` dispute updates; a dispute record's acquirer record id is `dsp_…-chargeback` (and so on) |

## Data (V6)

- **`disputes`:** the issuer's id and a request hash (unique per issuer), the authorization, both
  members, amount and currency, reason, status, evidence, outcome, closed reason, `respond_by`,
  `change_seq` (unique, from the `dispute_changes` sequence), timestamps. CHECKs tie `outcome`,
  `closed_reason` and `closed_at` to `CLOSED`, and `evidence` to `represented_at`.
- **`clearing_records`:** batch ids nullable, `dispute_id` added; a CHECK makes sales and refunds have
  batches and dispute records a dispute; a unique index allows one record per dispute and type.
- **`dispute_notifications`:** the issuer outbox, one row per dispute and event.
- `members_acquirer_columns` relaxed: an issuer may hold an inbound key.

## Concurrency

- Filing locks the issuer's `disputeId` (advisory lock), then the authorization row, and reads the
  sale, refunds and disputes **in a new statement** after the lock (the READ COMMITTED pitfall noted
  in ClearingRepository). Clearing locks the same authorization row before reading refunds and
  disputes, so a refund and a dispute can't both take the last euro.
- Every transition locks the dispute row, re-reads it, checks the state and the deadline, and updates
  guarded by the state it read (`AND status = ?`, one row or an exception).
- Change numbers are taken under a transaction-scoped advisory lock (`dispute-changes`), so they
  follow commit order and `?after=` never skips a change.
- Acquirer record ids are unique only among the acquirer's own records (a partial index): the
  network's `dsp_…-arbitration` can't be taken first by an acquirer to block a ruling.
- The sweeper re-checks the deadline under the lock, so an answer that races it wins or loses cleanly.
- The outbox claims with a lease and `FOR UPDATE SKIP LOCKED`, and marks delivered fenced by the
  attempt number, like the other outboxes.

## Tests (`DisputeTest`)

Accepting a chargeback (polling, repeat, late representment, the issuer's update, the settlement
lines and net); representment, escalation and ruling (three records netting to the issuer); the
issuer accepting (and a refund allowed again); filing idempotency; amount limits shared with refunds,
unknown, uncleared, other-currency and other-issuer sales; eight concurrent filings for the whole sale
(one wins); both deadlines; an issuer report held until its dispute updates are delivered; keys and
ownership on every interface. After the reviews: an acquirer squatting the arbitration record's id,
a refund racing a filing for the last euro (5 rounds), accept racing represent, an answer after the
deadline before the sweeper, and an acquirer that doesn't take disputes.

## Reviews

Money review: the record-id squat (fixed with the partial index), late answers before the sweep,
unguarded updates, missing race tests (all fixed). Contract review: dispute lines would break
members that can't read them (rollout guard and spec text for unknown types), polling could skip
changes (commit-ordered numbers), `disputeId` meant two things (the issuer's is `issuerDisputeId`),
the dispute-update timeout (30 s, documented), the replay header (common one). Responses are checked against issuer-api, acquirer and operator specs,
and pushed updates against issuer.yaml.

## Left to the members

N6 (neobank) files on behalf of the cardholder, credits them provisionally, receives updates and
reconciles dispute lines; PR7 (processor) polls disputes, lets the merchant accept or represent, and
books dispute lines against the merchant.
