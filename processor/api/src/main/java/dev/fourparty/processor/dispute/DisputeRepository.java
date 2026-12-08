package dev.fourparty.processor.dispute;

import dev.fourparty.processor.payment.NetworkClient;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Disputes, the poll cursor, and what disputes hold of a payment (V7). */
@Repository
class DisputeRepository {

    private static final String COLUMNS = """
            id, network_dispute_id, merchant_id, payment_id, amount_minor, currency, reason_code, note, status,
            evidence, outcome, closed_reason, respond_by, sequence, opened_at, updated_at
            """;

    private final JdbcTemplate jdbc;

    DisputeRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    long cursor() {
        return jdbc.queryForObject("SELECT next_after FROM dispute_poll_cursor", Long.class);
    }

    /** Locks the cursor: one poll at a time applies changes and moves it. */
    long lockCursor() {
        return jdbc.queryForObject("SELECT next_after FROM dispute_poll_cursor FOR UPDATE", Long.class);
    }

    void moveCursor(long nextAfter, Instant now) {
        jdbc.update(
                "UPDATE dispute_poll_cursor SET next_after = ?, updated_at = ? WHERE next_after < ?",
                nextAfter,
                Timestamp.from(now),
                nextAfter);
    }

    /**
     * Locks one of our payments and returns its merchant. Payments are locked before disputes, as
     * settlement does, so the two never wait on each other in opposite orders.
     */
    Optional<UUID> lockPayment(UUID paymentId) {
        return jdbc
                .queryForList("SELECT merchant_id FROM payments WHERE id = ? FOR NO KEY UPDATE", UUID.class, paymentId)
                .stream()
                .findFirst();
    }

    /** Locks these payments in id order (settlement's order), so a page and a report can't deadlock. */
    void lockPayments(java.util.List<UUID> ids) {
        if (ids.isEmpty()) {
            return;
        }
        jdbc.query("SELECT 1 FROM payments WHERE id = ANY (?) ORDER BY id FOR NO KEY UPDATE", rs -> {}, (Object)
                ids.toArray(UUID[]::new));
    }

    /** What disputes hold of the payment, by {@code deltaMinor} (negative when a merchant wins). */
    void hold(UUID paymentId, long deltaMinor) {
        if (jdbc.update(
                        "UPDATE payments SET disputed_amount_minor = disputed_amount_minor + ? WHERE id = ?",
                        deltaMinor,
                        paymentId)
                != 1) {
            throw new IllegalStateException("Payment " + paymentId + " not found");
        }
    }

    Optional<Dispute> lockByNetworkId(String networkDisputeId) {
        return jdbc
                .query(
                        "SELECT " + COLUMNS + " FROM disputes WHERE network_dispute_id = ? FOR UPDATE",
                        DisputeRepository::dispute,
                        networkDisputeId)
                .stream()
                .findFirst();
    }

    Optional<Dispute> find(UUID merchantId, UUID id) {
        return jdbc
                .query(
                        "SELECT " + COLUMNS + " FROM disputes WHERE id = ? AND merchant_id = ?",
                        DisputeRepository::dispute,
                        id,
                        merchantId)
                .stream()
                .findFirst();
    }

    Optional<Dispute> find(UUID id) {
        return jdbc.query("SELECT " + COLUMNS + " FROM disputes WHERE id = ?", DisputeRepository::dispute, id).stream()
                .findFirst();
    }

    List<Dispute> latest(UUID merchantId, int limit) {
        return jdbc.query(
                "SELECT " + COLUMNS + " FROM disputes WHERE merchant_id = ? ORDER BY opened_at DESC, id DESC LIMIT ?",
                DisputeRepository::dispute,
                merchantId,
                limit);
    }

    UUID insert(NetworkClient.NetworkDispute d, UUID merchantId, UUID paymentId, Instant now) {
        return jdbc.queryForObject(
                """
                INSERT INTO disputes (network_dispute_id, merchant_id, payment_id, original_message_id, amount_minor,
                    currency, reason_code, note, status, evidence, outcome, closed_reason, respond_by, sequence,
                    opened_at, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id
                """,
                UUID.class,
                d.id(),
                merchantId,
                paymentId,
                d.originalMessageId(),
                d.amountMinor(),
                d.currency(),
                d.reasonCode(),
                d.note(),
                d.status(),
                d.evidence(),
                d.outcome(),
                d.closedReason(),
                d.respondBy() == null ? null : Timestamp.from(d.respondBy()),
                d.sequence(),
                Timestamp.from(d.createdAt()),
                Timestamp.from(now),
                Timestamp.from(now));
    }

    /** Moves a dispute to a newer state of the network's; never back to an older one. */
    boolean update(UUID id, NetworkClient.NetworkDispute d, Instant now) {
        return jdbc.update(
                        """
                        UPDATE disputes SET status = ?, evidence = ?, outcome = ?, closed_reason = ?, respond_by = ?,
                            sequence = ?, updated_at = ?
                        WHERE id = ? AND sequence < ?
                        """,
                        d.status(),
                        d.evidence(),
                        d.outcome(),
                        d.closedReason(),
                        d.respondBy() == null ? null : Timestamp.from(d.respondBy()),
                        d.sequence(),
                        Timestamp.from(now),
                        id,
                        d.sequence())
                == 1;
    }

    private static Dispute dispute(ResultSet rs, int n) throws SQLException {
        Timestamp respondBy = rs.getTimestamp("respond_by");
        return new Dispute(
                rs.getObject("id", UUID.class),
                rs.getString("network_dispute_id"),
                rs.getObject("merchant_id", UUID.class),
                rs.getObject("payment_id", UUID.class),
                rs.getLong("amount_minor"),
                rs.getString("currency"),
                rs.getString("reason_code"),
                rs.getString("note"),
                rs.getString("status"),
                rs.getString("evidence"),
                rs.getString("outcome"),
                rs.getString("closed_reason"),
                respondBy == null ? null : respondBy.toInstant(),
                rs.getLong("sequence"),
                rs.getTimestamp("opened_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }
}
