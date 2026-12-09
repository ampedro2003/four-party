package dev.fourparty.processor.terminal;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Terminal sessions in explicit SQL (PR3 design). */
@Repository
class TerminalRepository {

    private static final String COLUMNS = """
            id, merchant_id, amount_minor, currency, reference, return_url, status, attempts, paying_key,
            payment_id, created_at, expires_at, updated_at, channel, customer_ref
            """;

    private final JdbcTemplate jdbc;

    TerminalRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    void lockKey(UUID merchantId, String idempotencyKey) {
        jdbc.queryForList(
                "SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", "ts|" + merchantId + "|" + idempotencyKey);
    }

    record Keyed(TerminalSession session, String fingerprint) {}

    Optional<Keyed> findByKey(UUID merchantId, String idempotencyKey) {
        return jdbc
                .query(
                        "SELECT " + COLUMNS
                                + ", request_fingerprint FROM terminal_sessions WHERE merchant_id = ? AND idempotency_key = ?",
                        (rs, n) -> new Keyed(session(rs, n), rs.getString("request_fingerprint")),
                        merchantId,
                        idempotencyKey)
                .stream()
                .findFirst();
    }

    UUID insert(
            UUID merchantId,
            String idempotencyKey,
            String fingerprint,
            long amountMinor,
            String currency,
            String reference,
            String returnUrl,
            String channel,
            String customerRef,
            Instant now,
            Instant expiresAt) {
        return jdbc.queryForObject(
                """
                INSERT INTO terminal_sessions (merchant_id, idempotency_key, request_fingerprint, amount_minor, currency,
                    reference, return_url, channel, customer_ref, created_at, expires_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                RETURNING id
                """,
                UUID.class,
                merchantId,
                idempotencyKey,
                fingerprint,
                amountMinor,
                currency,
                reference,
                returnUrl,
                channel,
                customerRef,
                Timestamp.from(now),
                Timestamp.from(expiresAt),
                Timestamp.from(now));
    }

    Optional<TerminalSession> find(UUID id) {
        return jdbc
                .query("SELECT " + COLUMNS + " FROM terminal_sessions WHERE id = ?", TerminalRepository::session, id)
                .stream()
                .findFirst();
    }

    Optional<TerminalSession> lock(UUID id) {
        return jdbc
                .query(
                        "SELECT " + COLUMNS + " FROM terminal_sessions WHERE id = ? FOR NO KEY UPDATE",
                        TerminalRepository::session,
                        id)
                .stream()
                .findFirst();
    }

    /** OPEN → PAYING, remembering which page attempt holds it. */
    void startPaying(UUID id, String key, Instant now) {
        jdbc.update(
                "UPDATE terminal_sessions SET status = 'PAYING', paying_key = ?, attempts = attempts + 1, updated_at = ? WHERE id = ? AND status = 'OPEN'",
                key,
                Timestamp.from(now),
                id);
    }

    /**
     * PAYING → OPEN with no payment made (the attempt never reached the network). Only for the attempt
     * that holds the session: a stale call matches nothing.
     */
    boolean abandonPaying(UUID id, String key, Instant now) {
        return jdbc.update(
                        "UPDATE terminal_sessions SET status = 'OPEN', paying_key = NULL, attempts = attempts - 1, updated_at = ? WHERE id = ? AND status = 'PAYING' AND paying_key = ?",
                        Timestamp.from(now),
                        id,
                        key)
                == 1;
    }

    /**
     * A wrong 3-D Secure code (ADR 0042) uses up an attempt, like a decline: the session closes after
     * the last. Only an open, unexpired session; false otherwise (the caller says why).
     */
    boolean failChallenge(UUID id, int maxAttempts, Instant now) {
        return jdbc.update("""
                        UPDATE terminal_sessions SET attempts = attempts + 1, updated_at = ?,
                            status = CASE WHEN attempts + 1 >= ? THEN 'CLOSED' ELSE status END
                        WHERE id = ? AND status = 'OPEN' AND expires_at > ?
                        """, Timestamp.from(now), maxAttempts, id, Timestamp.from(now)) == 1;
    }

    /** OPEN → CLOSED once the session's time is up. */
    void closeExpired(UUID id, Instant now) {
        jdbc.update(
                "UPDATE terminal_sessions SET status = 'CLOSED', updated_at = ? WHERE id = ? AND status = 'OPEN' AND expires_at <= ?",
                Timestamp.from(now),
                id,
                Timestamp.from(now));
    }

    /** PAYING → COMPLETED (authorized), or OPEN / CLOSED (try another card, or no attempts left). */
    /** Only for the attempt that holds the session (false otherwise: it moved on). */
    boolean finishPaying(UUID id, String key, UUID paymentId, boolean authorized, Instant now) {
        return jdbc.update("""
                        UPDATE terminal_sessions SET payment_id = ?, paying_key = NULL, updated_at = ?,
                            status = CASE WHEN ? THEN 'COMPLETED' WHEN attempts >= 5 THEN 'CLOSED' ELSE 'OPEN' END
                        WHERE id = ? AND status = 'PAYING' AND paying_key = ?
                        """, paymentId, Timestamp.from(now), authorized, id, key) == 1;
    }

    private static TerminalSession session(ResultSet rs, int rowNum) throws SQLException {
        return new TerminalSession(
                rs.getObject("id", UUID.class),
                rs.getObject("merchant_id", UUID.class),
                rs.getLong("amount_minor"),
                rs.getString("currency"),
                rs.getString("reference"),
                rs.getString("return_url"),
                rs.getString("status"),
                rs.getInt("attempts"),
                rs.getString("paying_key"),
                rs.getObject("payment_id", UUID.class),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("expires_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant(),
                rs.getString("channel"),
                rs.getString("customer_ref"));
    }
}
