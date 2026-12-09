package dev.fourparty.neobank.dispute;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Card disputes and their postings (V12; N6 design). */
@Repository
class DisputeRepository {

    private static final String SELECT = """
            SELECT d.id, d.user_id, d.authorization_id, a.account_id, a.card_id, c.last4, a.merchant_name,
                a.message_id, coalesce(a.hold_transaction_id, a.clearing_transaction_id) AS payment_transaction_id,
                d.amount_minor, d.currency, d.reason_code, d.note, d.status, d.network_dispute_id,
                d.rejection_reason, d.merchant_evidence, d.outcome, d.closed_reason, d.respond_by, d.attempts,
                d.created_at, d.updated_at
            FROM card_disputes d
            JOIN card_authorizations a ON a.id = d.authorization_id
            JOIN cards c ON c.id = a.card_id
            """;

    private final JdbcTemplate jdbc;

    DisputeRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** A card payment of this user that money was taken for, with what is left to dispute. */
    record Disputable(
            UUID authorizationId,
            String currency,
            long clearedMinor,
            long refundedMinor,
            boolean accountClosed,
            boolean alreadyDisputed) {}

    /**
     * Locks the payment's authorization, then reads it in a new statement (a locking SELECT's subqueries
     * would read the snapshot from before the wait). The transaction may be the payment's hold or its
     * late clearing.
     */
    Optional<Disputable> lockDisputable(UUID userId, UUID transactionId) {
        List<UUID> locked = jdbc.queryForList("""
                SELECT a.id FROM card_authorizations a JOIN accounts acc ON acc.id = a.account_id
                WHERE (a.hold_transaction_id = ? OR a.clearing_transaction_id = ?) AND acc.user_id = ?
                FOR UPDATE OF a
                """, UUID.class, transactionId, transactionId, userId);
        if (locked.isEmpty()) {
            return Optional.empty();
        }
        return jdbc
                .query(
                        """
                        SELECT a.id, a.currency, a.cleared_amount_minor, acc.status = 'CLOSED' AS closed,
                            (SELECT coalesce(sum(r.amount_minor), 0) FROM card_clearings r
                             WHERE r.authorization_id = a.id AND r.type = 'REFUND' AND r.outcome <> 'UNMATCHED') AS refunded,
                            EXISTS (SELECT 1 FROM card_disputes d
                                    WHERE d.authorization_id = a.id AND d.status <> 'REJECTED') AS disputed
                        FROM card_authorizations a JOIN accounts acc ON acc.id = a.account_id
                        WHERE a.id = ?
                        """,
                        (rs, n) -> new Disputable(
                                rs.getObject("id", UUID.class),
                                rs.getString("currency"),
                                rs.getLong("cleared_amount_minor"),
                                rs.getLong("refunded"),
                                rs.getBoolean("closed"),
                                rs.getBoolean("disputed")),
                        locked.getFirst())
                .stream()
                .findFirst();
    }

    UUID insert(
            UUID userId,
            UUID authorizationId,
            long amountMinor,
            String currency,
            String reasonCode,
            String note,
            Instant now) {
        return jdbc.queryForObject(
                """
                INSERT INTO card_disputes (user_id, authorization_id, amount_minor, currency, reason_code, note,
                    next_attempt_at, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id
                """,
                UUID.class,
                userId,
                authorizationId,
                amountMinor,
                currency,
                reasonCode,
                note,
                Timestamp.from(now),
                Timestamp.from(now),
                Timestamp.from(now));
    }

    Optional<CardDispute> find(UUID id) {
        return jdbc.query(SELECT + " WHERE d.id = ?", DisputeRepository::dispute, id).stream()
                .findFirst();
    }

    Optional<CardDispute> lock(UUID id) {
        jdbc.query("SELECT 1 FROM card_disputes WHERE id = ? FOR UPDATE", rs -> {}, id);
        return find(id);
    }

    Optional<UUID> idByNetworkId(String networkId) {
        return jdbc
                .queryForList("SELECT id FROM card_disputes WHERE network_dispute_id = ?", UUID.class, networkId)
                .stream()
                .findFirst();
    }

    List<CardDispute> forUser(UUID userId, int limit) {
        return jdbc.query(
                SELECT + " WHERE d.user_id = ? ORDER BY d.created_at DESC, d.id DESC LIMIT ?",
                DisputeRepository::dispute,
                userId,
                limit);
    }

    /** Claims disputes waiting to be filed, with a lease (SKIP LOCKED, so instances share the work). */
    List<UUID> claimSubmitting(Instant now, Instant leaseUntil, int limit) {
        return jdbc.queryForList("""
                UPDATE card_disputes SET next_attempt_at = ?, attempts = attempts + 1
                WHERE id IN (SELECT id FROM card_disputes WHERE status = 'SUBMITTING' AND next_attempt_at <= ?
                             ORDER BY next_attempt_at LIMIT ? FOR UPDATE SKIP LOCKED)
                RETURNING id
                """, UUID.class, Timestamp.from(leaseUntil), Timestamp.from(now), limit);
    }

    void retryAt(UUID id, Instant at) {
        jdbc.update(
                "UPDATE card_disputes SET next_attempt_at = ? WHERE id = ? AND status = 'SUBMITTING'",
                Timestamp.from(at),
                id);
    }

    /** Guarded: only a dispute still waiting to be filed (ADR 0008). */
    int reject(UUID id, String reason, Instant now) {
        return jdbc.update(
                "UPDATE card_disputes SET status = 'REJECTED', rejection_reason = ?, updated_at = ? WHERE id = ? AND status = 'SUBMITTING'",
                reason,
                Timestamp.from(now),
                id);
    }

    /** The network's view, applied; guarded by the status the caller read under the lock. */
    int apply(UUID id, String from, NetworkDispute n, Instant now) {
        return jdbc.update(
                """
                UPDATE card_disputes SET status = ?, network_dispute_id = ?, merchant_evidence = ?, outcome = ?,
                    closed_reason = ?, respond_by = ?, updated_at = ?
                WHERE id = ? AND status = ?
                """,
                n.status(),
                n.networkId(),
                n.evidence(),
                n.outcome(),
                n.closedReason(),
                n.respondBy() == null ? null : Timestamp.from(n.respondBy()),
                Timestamp.from(now),
                id,
                from);
    }

    boolean posted(UUID disputeId, String type) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM card_dispute_postings WHERE dispute_id = ? AND type = ?)",
                Boolean.class,
                disputeId,
                type));
    }

    void insertPosting(
            UUID disputeId,
            String type,
            long amountMinor,
            String currency,
            boolean closedAccount,
            UUID transactionId,
            Instant now) {
        jdbc.update("""
                INSERT INTO card_dispute_postings (dispute_id, type, amount_minor, currency, closed_account,
                    transaction_id, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, disputeId, type, amountMinor, currency, closedAccount, transactionId, Timestamp.from(now));
    }

    boolean accountClosed(UUID accountId) {
        return Boolean.TRUE.equals(
                jdbc.queryForObject("SELECT status = 'CLOSED' FROM accounts WHERE id = ?", Boolean.class, accountId));
    }

    private static CardDispute dispute(ResultSet rs, int n) throws SQLException {
        Timestamp respondBy = rs.getTimestamp("respond_by");
        return new CardDispute(
                rs.getObject("id", UUID.class),
                rs.getObject("user_id", UUID.class),
                rs.getObject("authorization_id", UUID.class),
                rs.getObject("account_id", UUID.class),
                rs.getObject("card_id", UUID.class),
                rs.getString("last4"),
                rs.getString("merchant_name"),
                rs.getString("message_id"),
                rs.getObject("payment_transaction_id", UUID.class),
                rs.getLong("amount_minor"),
                rs.getString("currency"),
                rs.getString("reason_code"),
                rs.getString("note"),
                rs.getString("status"),
                rs.getString("network_dispute_id"),
                rs.getString("rejection_reason"),
                rs.getString("merchant_evidence"),
                rs.getString("outcome"),
                rs.getString("closed_reason"),
                respondBy == null ? null : respondBy.toInstant(),
                rs.getInt("attempts"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }
}
