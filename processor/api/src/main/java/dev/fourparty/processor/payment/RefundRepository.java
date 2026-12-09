package dev.fourparty.processor.payment;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Refunds (V5; ADR 0033), in explicit SQL. Clearing and settlement update them through their own SQL. */
@Repository
class RefundRepository {

    private static final String COLUMNS = """
            id, merchant_id, payment_id, amount_minor, currency, reason, status, clearing_status, clearing_id,
            failure_reason, created_at, updated_at, settled_at
            """;

    private final JdbcTemplate jdbc;

    RefundRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    record Keyed(Refund refund, String fingerprint) {}

    Optional<Keyed> findByKey(UUID merchantId, String idempotencyKey) {
        return jdbc
                .query(
                        "SELECT " + COLUMNS
                                + ", request_fingerprint FROM refunds WHERE merchant_id = ? AND idempotency_key = ?",
                        (rs, n) -> new Keyed(refund(rs, n), rs.getString("request_fingerprint")),
                        merchantId,
                        idempotencyKey)
                .stream()
                .findFirst();
    }

    Optional<Refund> find(UUID id) {
        return jdbc.query("SELECT " + COLUMNS + " FROM refunds WHERE id = ?", RefundRepository::refund, id).stream()
                .findFirst();
    }

    Optional<Refund> find(UUID merchantId, UUID id) {
        return jdbc
                .query(
                        "SELECT " + COLUMNS + " FROM refunds WHERE id = ? AND merchant_id = ?",
                        RefundRepository::refund,
                        id,
                        merchantId)
                .stream()
                .findFirst();
    }

    List<Refund> ofPayment(UUID merchantId, UUID paymentId) {
        return jdbc.query(
                "SELECT " + COLUMNS + " FROM refunds WHERE merchant_id = ? AND payment_id = ? ORDER BY created_at, id",
                RefundRepository::refund,
                merchantId,
                paymentId);
    }

    List<Refund> latest(UUID merchantId, int limit) {
        return jdbc.query(
                "SELECT " + COLUMNS + " FROM refunds WHERE merchant_id = ? ORDER BY created_at DESC, id DESC LIMIT ?",
                RefundRepository::refund,
                merchantId,
                limit);
    }

    UUID insert(
            UUID merchantId,
            UUID paymentId,
            String idempotencyKey,
            String fingerprint,
            long amountMinor,
            String currency,
            String reason,
            Instant now) {
        return jdbc.queryForObject(
                """
                INSERT INTO refunds (merchant_id, payment_id, idempotency_key, request_fingerprint, amount_minor,
                    currency, reason, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id
                """,
                UUID.class,
                merchantId,
                paymentId,
                idempotencyKey,
                fingerprint,
                amountMinor,
                currency,
                reason,
                Timestamp.from(now),
                Timestamp.from(now));
    }

    private static Refund refund(ResultSet rs, int n) throws SQLException {
        return new Refund(
                rs.getObject("id", UUID.class),
                rs.getObject("merchant_id", UUID.class),
                rs.getObject("payment_id", UUID.class),
                rs.getLong("amount_minor"),
                rs.getString("currency"),
                rs.getString("reason"),
                rs.getString("status"),
                rs.getString("clearing_status"),
                rs.getString("clearing_id"),
                rs.getString("failure_reason"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant(),
                rs.getTimestamp("settled_at") == null
                        ? null
                        : rs.getTimestamp("settled_at").toInstant());
    }
}
