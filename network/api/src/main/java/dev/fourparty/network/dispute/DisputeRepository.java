package dev.fourparty.network.dispute;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Disputes, their money records and the issuer notification outbox (ADR 0036). */
@Repository
class DisputeRepository {

    private static final String COLUMNS = """
            d.id, d.authorization_id, d.issuer_id, i.code AS issuer_code, d.acquirer_id, q.code AS acquirer_code,
            d.issuer_dispute_id, d.request_hash, d.amount_minor, d.currency, d.reason_code, d.note, d.status,
            d.evidence, d.outcome, d.closed_reason, d.respond_by, d.change_seq, d.created_at, d.updated_at,
            d.represented_at, d.closed_at, a.acquirer_message_id
            """;
    private static final String FROM = """
            FROM disputes d JOIN members i ON i.id = d.issuer_id JOIN members q ON q.id = d.acquirer_id
            JOIN authorizations a ON a.id = d.authorization_id
            """;

    private final JdbcTemplate jdbc;

    DisputeRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** What a sale has left to dispute; read after locking its authorization. */
    record Disputable(
            UUID authorizationId,
            UUID acquirerId,
            boolean acquirerTakesDisputes,
            String currency,
            long clearedMinor,
            long takenMinor) {}

    /**
     * Locks the issuer's authorization, then reads its sale, refunds and disputes in a new statement (a
     * locking SELECT's subqueries would read the snapshot from before the wait; see ClearingRepository).
     */
    Optional<Disputable> lockDisputable(UUID issuerId, UUID authorizationId) {
        List<UUID> locked = jdbc.queryForList(
                "SELECT id FROM authorizations WHERE id = ? AND issuer_id = ? FOR UPDATE",
                UUID.class,
                authorizationId,
                issuerId);
        if (locked.isEmpty()) {
            return Optional.empty();
        }
        return jdbc
                .query(
                        """
                        SELECT s.authorization_id, s.acquirer_id, q.disputes_enabled, s.currency, s.amount_minor AS cleared,
                            (SELECT coalesce(sum(r.amount_minor), 0) FROM clearing_records r
                             WHERE r.authorization_id = s.authorization_id AND r.type = 'REFUND')
                          + (SELECT coalesce(sum(d.amount_minor), 0) FROM disputes d
                             WHERE d.authorization_id = s.authorization_id) AS taken
                        FROM clearing_records s JOIN members q ON q.id = s.acquirer_id
                        WHERE s.authorization_id = ? AND s.type = 'SALE'
                        """,
                        (rs, n) -> new Disputable(
                                rs.getObject("authorization_id", UUID.class),
                                rs.getObject("acquirer_id", UUID.class),
                                rs.getBoolean("disputes_enabled"),
                                rs.getString("currency"),
                                rs.getLong("cleared"),
                                rs.getLong("taken")),
                        authorizationId)
                .stream()
                .findFirst()
                .or(() -> Optional.of(new Disputable(authorizationId, null, false, null, 0, 0)));
    }

    /** Serialises filings under one issuer id, so a replay and its original can't both insert. */
    void lockIssuerDisputeId(UUID issuerId, String issuerDisputeId) {
        jdbc.query(
                "SELECT pg_advisory_xact_lock(hashtextextended(?, 0))",
                rs -> {},
                "dispute:" + issuerId + ":" + issuerDisputeId);
    }

    Optional<Dispute> findByIssuerDisputeId(UUID issuerId, String issuerDisputeId) {
        return jdbc
                .query(
                        "SELECT " + COLUMNS + FROM + " WHERE d.issuer_id = ? AND d.issuer_dispute_id = ?",
                        DisputeRepository::dispute,
                        issuerId,
                        issuerDisputeId)
                .stream()
                .findFirst();
    }

    /**
     * Numbers dispute changes in commit order (C5 contract review): every writer takes this lock before
     * taking a change number and holds it to commit, so an acquirer polling "after n" never misses a
     * change that committed later with a smaller number.
     */
    private void serializeChanges() {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended('dispute-changes', 0))", rs -> {});
    }

    UUID insert(
            UUID authorizationId,
            UUID issuerId,
            UUID acquirerId,
            String issuerDisputeId,
            String requestHash,
            long amountMinor,
            String currency,
            String reasonCode,
            String note,
            Instant respondBy,
            Instant now) {
        serializeChanges();
        return jdbc.queryForObject(
                """
                INSERT INTO disputes (authorization_id, issuer_id, acquirer_id, issuer_dispute_id, request_hash,
                    amount_minor, currency, reason_code, note, respond_by, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id
                """,
                UUID.class,
                authorizationId,
                issuerId,
                acquirerId,
                issuerDisputeId,
                requestHash,
                amountMinor,
                currency,
                reasonCode,
                note,
                Timestamp.from(respondBy),
                Timestamp.from(now),
                Timestamp.from(now));
    }

    /** One money record per step of a dispute (unique index): CHARGEBACK, REPRESENTMENT, ARBITRATION. */
    void insertRecord(Dispute d, String type, String recordId, Instant now) {
        jdbc.update(
                """
                INSERT INTO clearing_records (authorization_id, acquirer_id, acquirer_record_id, issuer_id,
                    amount_minor, currency, created_at, type, dispute_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                d.authorizationId(),
                d.acquirerId(),
                recordId,
                d.issuerId(),
                d.amountMinor(),
                d.currency(),
                Timestamp.from(now),
                type,
                d.id());
    }

    Optional<Dispute> find(UUID id) {
        return jdbc.query("SELECT " + COLUMNS + FROM + " WHERE d.id = ?", DisputeRepository::dispute, id).stream()
                .findFirst();
    }

    Optional<Dispute> lock(UUID id) {
        jdbc.query("SELECT 1 FROM disputes WHERE id = ? FOR UPDATE", rs -> {}, id);
        return find(id);
    }

    /**
     * Moves a dispute on from {@code from}; every change takes the next change number. Guarded (ADR 0008):
     * callers lock and check first, so a dispute that moved meanwhile fails loudly, never overwritten.
     */
    void update(
            UUID id,
            String from,
            String status,
            String evidence,
            String outcome,
            String closedReason,
            Instant respondBy,
            Instant now) {
        serializeChanges();
        int changed = jdbc.update(
                """
                UPDATE disputes SET status = ?, evidence = coalesce(?, evidence),
                    represented_at = CASE WHEN ?::text IS NOT NULL AND represented_at IS NULL THEN ?::timestamptz ELSE represented_at END,
                    outcome = ?, closed_reason = ?, respond_by = coalesce(?::timestamptz, respond_by),
                    closed_at = CASE WHEN ?::text = 'CLOSED' THEN ?::timestamptz END,
                    change_seq = nextval('dispute_changes'), updated_at = ?
                WHERE id = ? AND status = ?
                """,
                status,
                evidence,
                evidence,
                Timestamp.from(now),
                outcome,
                closedReason,
                respondBy == null ? null : Timestamp.from(respondBy),
                status,
                Timestamp.from(now),
                Timestamp.from(now),
                id,
                from);
        if (changed != 1) {
            throw new IllegalStateException("Dispute " + id + " was not " + from);
        }
    }

    void notifyIssuer(Dispute d, String event, Instant now) {
        jdbc.update("""
                INSERT INTO dispute_notifications (dispute_id, issuer_id, event, next_attempt_at, created_at)
                VALUES (?, ?, ?, ?, ?) ON CONFLICT (dispute_id, event) DO NOTHING
                """, d.id(), d.issuerId(), event, Timestamp.from(now), Timestamp.from(now));
    }

    /** An acquirer's disputes changed after {@code after}, in change order. */
    List<Dispute> changes(UUID acquirerId, long after, int limit) {
        return jdbc.query(
                "SELECT " + COLUMNS + FROM
                        + " WHERE d.acquirer_id = ? AND d.change_seq > ? ORDER BY d.change_seq LIMIT ?",
                DisputeRepository::dispute,
                acquirerId,
                after,
                limit);
    }

    List<Dispute> latest(String status, int limit) {
        return status == null
                ? jdbc.query(
                        "SELECT " + COLUMNS + FROM + " ORDER BY d.created_at DESC, d.id DESC LIMIT ?",
                        DisputeRepository::dispute,
                        limit)
                : jdbc.query(
                        "SELECT " + COLUMNS + FROM
                                + " WHERE d.status = ? ORDER BY d.created_at DESC, d.id DESC LIMIT ?",
                        DisputeRepository::dispute,
                        status,
                        limit);
    }

    /** Open disputes past their deadline, oldest first. */
    List<UUID> lapsed(Instant now, int limit) {
        return jdbc.queryForList(
                "SELECT id FROM disputes WHERE status IN ('OPEN', 'REPRESENTED') AND respond_by < ? ORDER BY respond_by LIMIT ?",
                UUID.class,
                Timestamp.from(now),
                limit);
    }

    // --- The issuer notification outbox.

    record DueNotification(UUID id, UUID disputeId, String issuerCode, String event, int attempts) {}

    List<DueNotification> claimDue(Instant now, Instant leaseUntil, int limit) {
        return jdbc.query(
                """
                UPDATE dispute_notifications o SET next_attempt_at = ?, attempts = o.attempts + 1
                FROM members m
                WHERE m.id = o.issuer_id AND o.id IN (
                    SELECT id FROM dispute_notifications WHERE status = 'PENDING' AND next_attempt_at <= ?
                    ORDER BY next_attempt_at LIMIT ? FOR UPDATE SKIP LOCKED)
                RETURNING o.id, o.dispute_id, m.code, o.event, o.attempts
                """,
                (rs, n) -> new DueNotification(
                        rs.getObject("id", UUID.class),
                        rs.getObject("dispute_id", UUID.class),
                        rs.getString("code"),
                        rs.getString("event"),
                        rs.getInt("attempts")),
                Timestamp.from(leaseUntil),
                Timestamp.from(now),
                limit);
    }

    void delivered(DueNotification n, Instant now) {
        jdbc.update(
                "UPDATE dispute_notifications SET status = 'DELIVERED', delivered_at = ? WHERE id = ? AND attempts = ? AND status = 'PENDING'",
                Timestamp.from(now),
                n.id(),
                n.attempts());
    }

    void retryAt(DueNotification n, Instant at) {
        jdbc.update(
                "UPDATE dispute_notifications SET next_attempt_at = ? WHERE id = ? AND attempts = ? AND status = 'PENDING'",
                Timestamp.from(at),
                n.id(),
                n.attempts());
    }

    private static Dispute dispute(ResultSet rs, int n) throws SQLException {
        return new Dispute(
                rs.getObject("id", UUID.class),
                rs.getObject("authorization_id", UUID.class),
                rs.getObject("issuer_id", UUID.class),
                rs.getString("issuer_code"),
                rs.getObject("acquirer_id", UUID.class),
                rs.getString("acquirer_code"),
                rs.getString("acquirer_message_id"),
                rs.getString("issuer_dispute_id"),
                rs.getString("request_hash"),
                rs.getLong("amount_minor"),
                rs.getString("currency"),
                rs.getString("reason_code"),
                rs.getString("note"),
                rs.getString("status"),
                rs.getString("evidence"),
                rs.getString("outcome"),
                rs.getString("closed_reason"),
                rs.getTimestamp("respond_by").toInstant(),
                rs.getLong("change_seq"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant(),
                instant(rs, "represented_at"),
                instant(rs, "closed_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp t = rs.getTimestamp(column);
        return t == null ? null : t.toInstant();
    }
}
