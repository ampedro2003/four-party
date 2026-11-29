package dev.fourparty.neobank.idempotency;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * The {@code idempotency_keys} table, in explicit SQL (ADR 0004: idempotency keys are part of the money
 * path). Every method must run inside the caller's transaction; see {@link IdempotentExecutor}.
 *
 * <p>{@code user_id} is NULL for anonymous callers (signup). SQL's {@code =} never matches NULL, so the
 * lookups have one statement per case instead of {@code IS NOT DISTINCT FROM}, which can't use the
 * unique index.
 */
@Repository
public class IdempotencyKeyStore {

    private final JdbcTemplate jdbc;

    public IdempotencyKeyStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** A key row already committed by an earlier request. */
    public record StoredKey(String requestHash, Integer responseStatus, String responseBody) {}

    /**
     * Claims the key for this transaction. Returns true if this request is the first with this key.
     *
     * <p>The concurrency guarantee lives in this one statement. If another transaction has inserted the
     * same key and not committed yet, Postgres makes this INSERT <b>wait</b> on the unique index until
     * that transaction ends: if it commits, {@code ON CONFLICT DO NOTHING} inserts nothing and we return
     * false (then replay its response); if it rolls back, our row goes in and we return true.
     */
    public boolean tryClaim(UUID userId, String key, String requestHash, Instant now) {
        int inserted = jdbc.update("""
                INSERT INTO idempotency_keys (user_id, idempotency_key, request_hash, created_at)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (user_id, idempotency_key) DO NOTHING
                """, userId, key, requestHash, Timestamp.from(now));
        return inserted == 1;
    }

    /** Stores the response of the request that claimed the key, in the same transaction as its effect. */
    public void saveResponse(UUID userId, String key, int status, String body) {
        String sql = userId == null
                ? "UPDATE idempotency_keys SET response_status = ?, response_body = ?::jsonb"
                        + " WHERE user_id IS NULL AND idempotency_key = ?"
                : "UPDATE idempotency_keys SET response_status = ?, response_body = ?::jsonb"
                        + " WHERE user_id = ? AND idempotency_key = ?";
        Object[] args = userId == null ? new Object[] {status, body, key} : new Object[] {status, body, userId, key};
        int updated = jdbc.update(sql, args);
        if (updated != 1) {
            throw new IllegalStateException("Idempotency key row vanished inside its own transaction");
        }
    }

    /** The committed row for this key. READ COMMITTED: each statement sees everything committed before it. */
    public Optional<StoredKey> find(UUID userId, String key) {
        String sql = userId == null
                ? "SELECT request_hash, response_status, response_body::text FROM idempotency_keys"
                        + " WHERE user_id IS NULL AND idempotency_key = ?"
                : "SELECT request_hash, response_status, response_body::text FROM idempotency_keys"
                        + " WHERE user_id = ? AND idempotency_key = ?";
        Object[] args = userId == null ? new Object[] {key} : new Object[] {userId, key};
        List<StoredKey> rows = jdbc.query(
                sql,
                (rs, rowNum) -> new StoredKey(
                        rs.getString("request_hash"),
                        rs.getObject("response_status", Integer.class),
                        rs.getString("response_body")),
                args);
        return rows.stream().findFirst();
    }
}
