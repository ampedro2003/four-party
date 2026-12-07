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
     * Starts a run with up to {@code limit} captured payments nobody has sent yet, oldest first, and
     * marks them SUBMITTED in it. Empty if there is nothing to clear.
     */
    Optional<UUID> startRun(int limit, Instant now) {
        List<UUID> due = jdbc.queryForList("""
                SELECT id FROM payments WHERE status = 'CAPTURED' AND clearing_status IS NULL
                ORDER BY updated_at, id LIMIT ? FOR UPDATE
                """, UUID.class, limit);
        if (due.isEmpty()) {
            return Optional.empty();
        }
        UUID run = UUID.randomUUID();
        jdbc.update(
                "INSERT INTO clearing_runs (id, batch_id, record_count, created_at) VALUES (?, ?, ?, ?)",
                run,
                "clb-" + run,
                due.size(),
                Timestamp.from(now));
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
    record Record(UUID paymentId, long amountMinor, String currency) {}

    List<Record> records(UUID runId) {
        return jdbc.query(
                """
                SELECT id, captured_amount_minor, currency FROM payments
                WHERE clearing_run_id = ? ORDER BY id
                """,
                (rs, n) -> new Record(
                        rs.getObject("id", UUID.class), rs.getLong("captured_amount_minor"), rs.getString("currency")),
                runId);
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

    void answered(UUID runId, int accepted, int rejected, Instant now) {
        jdbc.update("""
                UPDATE clearing_runs SET status = 'ANSWERED', accepted = ?, rejected = ?, answered_at = ?
                WHERE id = ? AND status = 'SUBMITTED'
                """, accepted, rejected, Timestamp.from(now), runId);
    }

    /** The network refused the batch's content: its payments are REJECTED with the reason, for a human. */
    void refused(UUID runId, String reason, Instant now) {
        jdbc.update("""
                UPDATE payments SET clearing_status = 'REJECTED', clearing_rejection = ?, updated_at = ?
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
        jdbc.update(
                "UPDATE clearing_runs SET status = 'FAILED', answered_at = ? WHERE id = ? AND status = 'SUBMITTED'",
                Timestamp.from(now),
                runId);
    }
}
