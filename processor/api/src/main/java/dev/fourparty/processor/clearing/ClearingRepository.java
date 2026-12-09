package dev.fourparty.processor.clearing;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Clearing runs and the payments in them (V4; ADR 0031), in explicit SQL. */
@Repository
class ClearingRepository {

    private final JdbcTemplate jdbc;

    ClearingRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** One clearing run at a time, whoever starts it (the schedule or the admin API). */
    void lock() {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended('processor-clearing-run', 0))", rs -> {});
    }

    record Run(
            UUID id,
            String batchId,
            String status,
            int recordCount,
            Integer accepted,
            Integer rejected,
            int attempts) {}

    private static final String RUN_COLUMNS = "id, batch_id, status, record_count, accepted, rejected, attempts";

    private static Run run(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new Run(
                rs.getObject("id", UUID.class),
                rs.getString("batch_id"),
                rs.getString("status"),
                rs.getInt("record_count"),
                rs.getObject("accepted", Integer.class),
                rs.getObject("rejected", Integer.class),
                rs.getInt("attempts"));
    }

    /** The run still waiting for the network's answer, if any (at most one, by a unique index). */
    Optional<Run> openRun() {
        return jdbc
                .query(
                        "SELECT " + RUN_COLUMNS + " FROM clearing_runs WHERE status = 'SUBMITTED'",
                        ClearingRepository::run)
                .stream()
                .findFirst();
    }

    Run find(UUID id) {
        return jdbc.queryForObject(
                "SELECT " + RUN_COLUMNS + " FROM clearing_runs WHERE id = ?", ClearingRepository::run, id);
    }

    /**
     * Starts a run with up to {@code limit} records nobody has sent yet, oldest first: captured payments,
     * then refunds whose sale the network has accepted (ADR 0033), and marks them SUBMITTED in it. Empty
     * if there is nothing to clear.
     */
    Optional<UUID> startRun(int limit, Instant now) {
        List<UUID> due = jdbc.queryForList("""
                SELECT id FROM payments WHERE status = 'CAPTURED' AND clearing_status IS NULL
                ORDER BY updated_at, id LIMIT ? FOR UPDATE
                """, UUID.class, limit);
        List<UUID> dueRefunds =
                due.size() >= limit ? List.of() : jdbc.queryForList("""
                        SELECT r.id FROM refunds r JOIN payments p ON p.id = r.payment_id
                        WHERE r.status = 'PENDING' AND r.clearing_status IS NULL AND p.clearing_status = 'ACCEPTED'
                        ORDER BY r.created_at, r.id LIMIT ? FOR UPDATE OF r
                        """, UUID.class, limit - due.size());
        if (due.isEmpty() && dueRefunds.isEmpty()) {
            return Optional.empty();
        }
        UUID run = UUID.randomUUID();
        jdbc.update(
                "INSERT INTO clearing_runs (id, batch_id, record_count, created_at) VALUES (?, ?, ?, ?)",
                run,
                "clb-" + run,
                due.size() + dueRefunds.size(),
                Timestamp.from(now));
        for (UUID refund : dueRefunds) {
            jdbc.update(
                    "UPDATE refunds SET clearing_status = 'SUBMITTED', clearing_run_id = ?, updated_at = ? WHERE id = ?",
                    run,
                    Timestamp.from(now),
                    refund);
        }
        for (UUID payment : due) {
            jdbc.update(
                    "UPDATE payments SET clearing_status = 'SUBMITTED', clearing_run_id = ?, updated_at = ? WHERE id = ?",
                    run,
                    Timestamp.from(now),
                    payment);
        }
        return Optional.of(run);
    }

    /**
     * What the run sends: every payment in it, by its captured amount. The same on every resend, even
     * after a settlement report has told us a record's outcome (the network refuses a batch id with
     * different records).
     */
    record Record(UUID paymentId, UUID refundId, long amountMinor, String currency) {
        boolean refund() {
            return refundId != null;
        }
    }

    /** Payments first, then refunds, each by id: the same order on every resend. */
    List<Record> records(UUID runId) {
        return jdbc.query(
                """
                SELECT id AS payment_id, NULL::uuid AS refund_id, captured_amount_minor AS amount_minor, currency,
                    0 AS kind
                FROM payments WHERE clearing_run_id = ?
                UNION ALL
                SELECT payment_id, id, amount_minor, currency, 1 FROM refunds WHERE clearing_run_id = ?
                ORDER BY kind, refund_id, payment_id
                """,
                (rs, n) -> new Record(
                        rs.getObject("payment_id", UUID.class),
                        rs.getObject("refund_id", UUID.class),
                        rs.getLong("amount_minor"),
                        rs.getString("currency")),
                runId,
                runId);
    }

    boolean acceptRefund(UUID runId, UUID refundId, String clearingId, Instant now) {
        return jdbc.update("""
                UPDATE refunds SET clearing_status = 'ACCEPTED', clearing_id = ?, updated_at = ?
                WHERE id = ? AND clearing_run_id = ? AND clearing_status = 'SUBMITTED'
                """, clearingId, Timestamp.from(now), refundId, runId) == 1;
    }

    /** The network won't take the refund: it FAILED, and no money moves (ADR 0033). */
    boolean rejectRefund(UUID runId, UUID refundId, String reason, Instant now) {
        // Its amount is released on the payment, in the same statement, so it can be refunded again.
        return jdbc.update("""
                WITH failed AS (
                    UPDATE refunds SET clearing_status = 'REJECTED', status = 'FAILED', failure_reason = ?, updated_at = ?
                    WHERE id = ? AND clearing_run_id = ? AND clearing_status = 'SUBMITTED'
                    RETURNING payment_id, amount_minor)
                UPDATE payments p SET refunded_amount_minor = p.refunded_amount_minor - f.amount_minor
                FROM failed f WHERE p.id = f.payment_id
                """, reason, Timestamp.from(now), refundId, runId) == 1;
    }

    void attempted(UUID runId) {
        jdbc.update("UPDATE clearing_runs SET attempts = attempts + 1 WHERE id = ?", runId);
    }

    boolean accept(UUID runId, UUID paymentId, String clearingId, Instant now) {
        return jdbc.update("""
                UPDATE payments SET clearing_status = 'ACCEPTED', clearing_id = ?, updated_at = ?
                WHERE id = ? AND clearing_run_id = ? AND clearing_status = 'SUBMITTED'
                """, clearingId, Timestamp.from(now), paymentId, runId) == 1;
    }

    boolean reject(UUID runId, UUID paymentId, String reason, Instant now) {
        return jdbc.update("""
                UPDATE payments SET clearing_status = 'REJECTED', clearing_rejection = ?, updated_at = ?
                WHERE id = ? AND clearing_run_id = ? AND clearing_status = 'SUBMITTED'
                """, reason, Timestamp.from(now), paymentId, runId) == 1;
    }

    /**
     * Fails the unsent refunds of this run's sales the network rejected (SALE_NOT_CLEARED), releasing
     * their amounts on the payments. Returns them, for their refund.failed events.
     */
    List<UUID> failRefundsOfRejectedSales(UUID runId, Instant now) {
        return jdbc.queryForList("""
                WITH failed AS (
                    UPDATE refunds r SET status = 'FAILED', failure_reason = 'SALE_NOT_CLEARED', updated_at = ?
                    FROM payments p
                    WHERE p.id = r.payment_id AND p.clearing_run_id = ? AND p.clearing_status = 'REJECTED'
                      AND r.status = 'PENDING' AND r.clearing_status IS NULL
                    RETURNING r.id, r.payment_id, r.amount_minor),
                released AS (
                    UPDATE payments p SET refunded_amount_minor = p.refunded_amount_minor - s.total
                    FROM (SELECT payment_id, sum(amount_minor) AS total FROM failed GROUP BY payment_id) s
                    WHERE p.id = s.payment_id)
                SELECT id FROM failed ORDER BY id
                """, UUID.class, Timestamp.from(now), runId);
    }

    void answered(UUID runId, int accepted, int rejected, Instant now) {
        jdbc.update("""
                UPDATE clearing_runs SET status = 'ANSWERED', accepted = ?, rejected = ?, answered_at = ?
                WHERE id = ? AND status = 'SUBMITTED'
                """, accepted, rejected, Timestamp.from(now), runId);
    }

    /**
     * The network refused the batch's content: its payments and refunds are REJECTED with the reason,
     * for a human. A refund stays PENDING with its amount reserved: the network may have acted on it.
     */
    void refused(UUID runId, String reason, Instant now) {
        jdbc.update("""
                UPDATE payments SET clearing_status = 'REJECTED', clearing_rejection = ?, updated_at = ?
                WHERE clearing_run_id = ? AND clearing_status = 'SUBMITTED'
                """, reason, Timestamp.from(now), runId);
        jdbc.update("""
                UPDATE refunds SET clearing_status = 'REJECTED', clearing_rejection = ?, updated_at = ?
                WHERE clearing_run_id = ? AND clearing_status = 'SUBMITTED'
                """, reason, Timestamp.from(now), runId);
        jdbc.update(
                "UPDATE clearing_runs SET status = 'FAILED', answered_at = ? WHERE id = ? AND status = 'SUBMITTED'",
                Timestamp.from(now),
                runId);
    }

    /**
     * The network refused our key: the run is closed and its payments go back to be sent in a
     * new batch (a record accepted before comes back as DUPLICATE_RECORD, so nothing clears twice).
     */
    void failed(UUID runId, Instant now) {
        jdbc.update("""
                UPDATE payments SET clearing_status = NULL, clearing_run_id = NULL, updated_at = ?
                WHERE clearing_run_id = ? AND clearing_status = 'SUBMITTED'
                """, Timestamp.from(now), runId);
        jdbc.update("""
                UPDATE refunds SET clearing_status = NULL, clearing_run_id = NULL, updated_at = ?
                WHERE clearing_run_id = ? AND clearing_status = 'SUBMITTED'
                """, Timestamp.from(now), runId);
        jdbc.update(
                "UPDATE clearing_runs SET status = 'FAILED', answered_at = ? WHERE id = ? AND status = 'SUBMITTED'",
                Timestamp.from(now),
                runId);
    }
}
