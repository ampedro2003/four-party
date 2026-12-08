# C4: Settlement and fees (network)

The design for the network's fourth stage. It builds on [C3](C3-clearing.md); ADR 0029 records the
model. The user delegated the decisions.

**Demo at the end of C4 (no processor yet):**
1. As in C3: `pay.sh` authorizes €100.00 and €70.00, and `clear.sh` clears €100.00 and €62.50.
2. `curl -X POST localhost:8081/v1/settlement-cycles -H 'Authorization: Bearer dev-operator-key-change-me' -H "Idempotency-Key: $(uuidgen)"`
   returns the cycle. For `cais`: gross €162.50, interchange €0.33, scheme fees €0.02, net −€162.19.
   For the stub acquirer, net +€162.14. The network keeps €0.05.
3. `curl localhost:8081/acquirer/v1/settlement-reports -H 'Authorization: Bearer dev-acquirer-key-change-me'`
   lists the acquirer's report; fetching it by id shows each line.
4. The report for `cais` is pushed once its clearing is delivered (N5 implements the receiving end).

## Decisions

| Question | Decision |
|---|---|
| Model | Net positions per cycle, fees per record (ADR 0029) |
| Rates | Interchange 20 bps, acquirer scheme fee 2 bps, issuer scheme fee 1 bp (`network.settlement.*`), stored on each cycle |
| Rounding | Half up per record: `(amount × bps + 5000) / 10000` in integer arithmetic (amounts are positive) |
| Closing | `POST /v1/settlement-cycles` with an `Idempotency-Key` (operator API), or the daily cut-off at 22:00 UTC (`cutoff-cron`, key `cutoff-<date>`, so several instances close once). An advisory lock serializes closes |
| Business date | The UTC date of the close |
| Reports | One per member, cycle and currency (`str_` ids). Issuers: pushed through an outbox once the issuer's clearing for the cycle was delivered. Acquirers: `GET /acquirer/v1/settlement-reports` (newest first, cursor) and `/{reportId}` with lines |
| Report amounts | Totals and `net` are never negative; `direction` is `PAY` or `RECEIVE` (conventions §1: no sign for direction). The database stores `net_minor` signed |

## Data (V4)

- **`settlement_cycles`:** `id`, `idempotency_key` (UNIQUE), `business_date`, the three rates,
  `record_count`, `closed_at`.
- **`clearing_records`** gains `cycle_id` and the three fees, all null until settled (CHECK: together).
- **`settlement_positions`:** `id` (the report id), `cycle_id`, `member_id`, `role`, `currency`,
  `record_count`, `gross_minor`, `interchange_minor`, `scheme_fee_minor`, `net_minor`. UNIQUE
  `(cycle_id, member_id, currency)`. A CHECK ties `net_minor` to the other columns by role.
- **`issuer_settlement_outbox`:** one row per issuer position, the same shape as the other outboxes.

## Changed after review

- The operator view's `net` is never negative, with a `direction`, like the reports (conventions §1).
- The report outbox waits while any clearing batch of the cycle is not `DELIVERED` (not only
  `PENDING`), and claims 5 reports at a time so a claim is sent well within its lease.
- Tests: fees at exactly half a cent, four concurrent closes with one key, closes racing clearing
  (every record in exactly one cycle), and the cut-off run twice on one day.
- Specs: 401 on the settlement operations, retry timing, de-duplication by `reportId`, and the rollout
  rule for issuers.

## Invariants

- Every accepted clearing record is in at most one cycle, and its fees never change after.
- Per cycle and currency: the sum of all positions' `net_minor` plus the network's fees is zero.
- Each position's totals equal the sums of its lines.
- An issuer's report is delivered only after every clearing batch holding its records of that cycle.

## APIs

- **Operator API 1.1.0:** `POST /v1/settlement-cycles`, `GET /v1/settlement-cycles`, `GET /v1/settlement-cycles/{id}`.
- **Acquirer interface 1.2.0:** `GET /acquirer/v1/settlement-reports`, `GET /acquirer/v1/settlement-reports/{reportId}`.
- **Issuer interface 1.2.0:** `POST /network/v1/settlement-reports`, which every issuer must implement.

## Refunds (M3, ADR 0033)

Records keep magnitudes; at settlement a refund's amount and interchange count negative and its
scheme fees positive. Positions sum the signed values, so ADR 0029's net formulas hold unchanged: an
acquirer with more refunds than sales pays, its issuer receives. Report lines carry `type` and signed
amounts. Test (`SettlementTest`): a refund of a sale settled in an earlier cycle makes the acquirer
pay, the issuer receive, and the network keep its fees, summing to zero.
