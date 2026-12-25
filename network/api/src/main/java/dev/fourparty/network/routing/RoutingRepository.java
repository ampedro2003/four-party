package dev.fourparty.network.routing;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Authorizations, acquirer reversals and the issuer reversal outbox (V2; ADR 0023). */
@Repository
public class RoutingRepository {

    private final JdbcTemplate jdbc;

    public RoutingRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record Stored(
            UUID id,
            String requestHash,
            UUID issuerId,
            String issuerCode,
            String status,
            String responseCode,
            String authorizationCode) {}

    /** Serializes one acquirer message with its duplicates and its reversal, until the transaction ends. */
    public void lockMessage(UUID acquirerId, String messageId) {
        jdbc.query(
                "SELECT pg_advisory_xact_lock(hashtextextended(?, 0))",
                rs -> {},
                "acquirer-message:" + acquirerId + ":" + messageId);
    }

    Optional<Stored> find(UUID acquirerId, String messageId) {
        return jdbc
                .query(
                        """
                        SELECT a.id, a.request_hash, a.issuer_id, m.code, a.status, a.response_code, a.authorization_code
                        FROM authorizations a LEFT JOIN members m ON m.id = a.issuer_id
                        WHERE a.acquirer_id = ? AND a.acquirer_message_id = ?
                        """,
                        (rs, rowNum) -> new Stored(
                                rs.getObject("id", UUID.class),
                                rs.getString("request_hash"),
                                rs.getObject("issuer_id", UUID.class),
                                rs.getString("code"),
                                rs.getString("status"),
                                rs.getString("response_code"),
                                rs.getString("authorization_code")),
                        acquirerId,
                        messageId)
                .stream()
                .findFirst();
    }

    boolean reversalExists(UUID acquirerId, String originalMessageId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM acquirer_reversals WHERE acquirer_id = ? AND original_message_id = ?)",
                Boolean.class,
                acquirerId,
                originalMessageId));
    }

    /** A new authorization row; final at once ({@code responseCode} given) or PENDING (null). */
    UUID insert(
            UUID acquirerId,
            AuthorizationRequest r,
            String requestHash,
            String cardKey,
            UUID issuerId,
            String responseCode,
            Instant now) {
        return jdbc.queryForObject(
                """
                INSERT INTO authorizations (acquirer_id, acquirer_message_id, request_hash, issuer_id, bin_prefix, last4,
                    amount_minor, currency, merchant_name, mcc, status, response_code, created_at, answered_at, tokenized,
                    card_key)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                RETURNING id
                """,
                UUID.class,
                acquirerId,
                r.messageId(),
                requestHash,
                issuerId,
                // At most the first six digits, whatever prefix routed it: with the last four, never
                // enough to rebuild the number (an 11-digit prefix plus last four plus Luhn would be).
                r.pan().substring(0, 6),
                r.last4(),
                r.amountMinor(),
                r.currency(),
                r.merchantName(),
                r.mcc(),
                responseCode == null ? "PENDING" : "ANSWERED",
                responseCode,
                Timestamp.from(now),
                responseCode == null ? null : Timestamp.from(now),
                r.tokenized(),
                cardKey);
    }

    /** PENDING → ANSWERED, guarded: the first final answer wins (ADR 0023). */
    int answer(UUID id, String responseCode, String authorizationCode, Instant now) {
        return jdbc.update("""
                UPDATE authorizations SET status = 'ANSWERED', response_code = ?, authorization_code = ?, answered_at = ?
                WHERE id = ? AND status = 'PENDING'
                """, responseCode, authorizationCode, Timestamp.from(now), id);
    }

    /** PENDING → TIMED_OUT (91), guarded. */
    int timeOut(UUID id, Instant now) {
        return jdbc.update("""
                UPDATE authorizations SET status = 'TIMED_OUT', response_code = '91', answered_at = ?
                WHERE id = ? AND status = 'PENDING'
                """, Timestamp.from(now), id);
    }

    /**
     * PENDING authorizations older than the cutoff, locked (skipping any being concluded right now):
     * the network died or failed between recording and concluding them (ADR 0023, sweeper).
     */
    List<UUID> lockStalePending(Instant cutoff, int limit) {
        return jdbc.queryForList("""
                SELECT id FROM authorizations WHERE status = 'PENDING' AND created_at < ?
                ORDER BY created_at LIMIT ? FOR UPDATE SKIP LOCKED
                """, UUID.class, Timestamp.from(cutoff), limit);
    }

    /** Locks an authorization's row, if it exists, against clearing it concurrently (C3 review). */
    void lockRow(UUID authorizationId) {
        jdbc.query("SELECT 1 FROM authorizations WHERE id = ? FOR UPDATE", rs -> {}, authorizationId);
    }

    /** Whether a clearing record presented this authorization (C3; ADR 0028). */
    boolean isCleared(UUID authorizationId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM clearing_records WHERE authorization_id = ?)",
                Boolean.class,
                authorizationId));
    }

    void insertAcquirerReversal(
            UUID acquirerId, String originalMessageId, String messageId, String reason, Instant now) {
        jdbc.update("""
                INSERT INTO acquirer_reversals (acquirer_id, original_message_id, message_id, reason, received_at)
                VALUES (?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
                """, acquirerId, originalMessageId, messageId, reason, Timestamp.from(now));
    }

    /** At most one reversal per authorization; a second request for one is a no-op. */
    void enqueueReversal(UUID authorizationId, String reason, Instant now) {
        jdbc.update("""
                INSERT INTO issuer_reversal_outbox (authorization_id, reason, next_attempt_at, created_at)
                VALUES (?, ?, ?, ?) ON CONFLICT (authorization_id) DO NOTHING
                """, authorizationId, reason, Timestamp.from(now), Timestamp.from(now));
    }

    public record DueReversal(UUID id, UUID authorizationId, String issuerCode, String reason, int attempts) {}

    /**
     * Claims due reversals with a lease (ADR 0014's pattern): pushes {@code next_attempt_at} past the
     * lease so another worker skips them, and commits before anything is sent.
     */
    List<DueReversal> claimDue(Instant now, Instant leaseUntil, int limit) {
        return jdbc.query(
                """
                UPDATE issuer_reversal_outbox o SET next_attempt_at = ?, attempts = o.attempts + 1
                FROM authorizations a JOIN members m ON m.id = a.issuer_id
                WHERE a.id = o.authorization_id AND o.id IN (
                    SELECT id FROM issuer_reversal_outbox
                    WHERE status = 'PENDING' AND next_attempt_at <= ?
                    ORDER BY next_attempt_at LIMIT ? FOR UPDATE SKIP LOCKED)
                RETURNING o.id, o.authorization_id, m.code, o.reason, o.attempts
                """,
                (rs, rowNum) -> new DueReversal(
                        rs.getObject("id", UUID.class),
                        rs.getObject("authorization_id", UUID.class),
                        rs.getString("code"),
                        rs.getString("reason"),
                        rs.getInt("attempts")),
                Timestamp.from(leaseUntil),
                Timestamp.from(now),
                limit);
    }

    /** Fenced by the claim's attempt number: a worker whose lease lapsed changes nothing (C3 review). */
    void delivered(DueReversal claim, Instant now) {
        jdbc.update(
                "UPDATE issuer_reversal_outbox SET status = 'DELIVERED', delivered_at = ? WHERE id = ? AND status = 'PENDING' AND attempts = ?",
                Timestamp.from(now),
                claim.id(),
                claim.attempts());
    }

    void retryAt(DueReversal claim, Instant at) {
        jdbc.update(
                "UPDATE issuer_reversal_outbox SET next_attempt_at = ? WHERE id = ? AND status = 'PENDING' AND attempts = ?",
                Timestamp.from(at),
                claim.id(),
                claim.attempts());
    }
}
