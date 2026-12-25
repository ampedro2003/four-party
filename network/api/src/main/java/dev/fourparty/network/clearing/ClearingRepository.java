package dev.fourparty.network.clearing;

import dev.fourparty.network.routing.IssuerClient;
import dev.fourparty.network.routing.RoutingService;
import dev.fourparty.network.web.PublicId;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Clearing batches, accepted records and the issuer clearing outbox (V3; ADR 0028). */
@Repository
public class ClearingRepository {

    private final JdbcTemplate jdbc;

    public ClearingRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Serializes one acquirer's batches until the transaction ends. */
    void lockAcquirer(UUID acquirerId) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", rs -> {}, "clearing-acquirer:" + acquirerId);
    }

    record StoredBatch(String requestHash, String response) {}

    Optional<StoredBatch> findBatch(UUID acquirerId, String batchId) {
        return jdbc
                .query(
                        "SELECT request_hash, response::text FROM clearing_batches WHERE acquirer_id = ? AND acquirer_batch_id = ?",
                        (rs, rowNum) -> new StoredBatch(rs.getString(1), rs.getString(2)),
                        acquirerId,
                        batchId)
                .stream()
                .findFirst();
    }

    /** The batch row first, so records can point at it; its answer is stored when complete. */
    UUID insertBatch(UUID acquirerId, String batchId, String requestHash, Instant now) {
        return jdbc.queryForObject("""
                INSERT INTO clearing_batches (acquirer_id, acquirer_batch_id, request_hash, response, received_at)
                VALUES (?, ?, ?, '{}'::jsonb, ?) RETURNING id
                """, UUID.class, acquirerId, batchId, requestHash, Timestamp.from(now));
    }

    void storeResponse(UUID batchId, String response) {
        jdbc.update("UPDATE clearing_batches SET response = ?::jsonb WHERE id = ?", response, batchId);
    }

    /** The id of the record accepted earlier under this record id, if any. */
    Optional<UUID> acceptedRecord(UUID acquirerId, String recordId) {
        return jdbc
                .queryForList(
                        "SELECT id FROM clearing_records WHERE acquirer_id = ? AND acquirer_record_id = ? AND dispute_id IS NULL",
                        UUID.class,
                        acquirerId,
                        recordId)
                .stream()
                .findFirst();
    }

    /**
     * What clearing needs to know about an authorization, with its row locked until the transaction
     * ends. A reversal locks the same row (C3 review), so the two can't interleave; a row lock, unlike an
     * advisory lock, takes no room in Postgres's shared lock table, whatever the batch size.
     */
    record Authorization(
            UUID id,
            UUID issuerId,
            String responseCode,
            long amountMinor,
            String currency,
            boolean reversed,
            boolean cleared,
            long clearedMinor,
            long refundedMinor) {}

    Optional<Authorization> findAuthorization(UUID acquirerId, String messageId) {
        // Lock first, then read in a new statement: in READ COMMITTED, a SELECT ... FOR UPDATE that waited
        // for a lock still evaluates its subqueries in the snapshot from before the wait, so it would miss
        // a reversal committed meanwhile (found by ClearingTest's race test).
        jdbc.query(
                "SELECT 1 FROM authorizations WHERE acquirer_id = ? AND acquirer_message_id = ? FOR UPDATE",
                rs -> {},
                acquirerId,
                messageId);
        return jdbc
                .query(
                        """
                        SELECT a.id, a.issuer_id, a.response_code, a.amount_minor, a.currency,
                            EXISTS (SELECT 1 FROM acquirer_reversals r
                                    WHERE r.acquirer_id = a.acquirer_id AND r.original_message_id = a.acquirer_message_id) AS reversed,
                            s.amount_minor AS cleared_minor,
                            -- Refunds, and disputes the acquirer hasn't won: the cardholder never gets the
                            -- same money back twice (ADR 0036).
                            (SELECT coalesce(sum(r.amount_minor), 0) FROM clearing_records r
                             WHERE r.authorization_id = a.id AND r.type = 'REFUND')
                          + (SELECT coalesce(sum(d.amount_minor), 0) FROM disputes d
                             WHERE d.authorization_id = a.id AND d.outcome IS DISTINCT FROM 'ACQUIRER_WON')
                                AS refunded_minor
                        FROM authorizations a
                        LEFT JOIN clearing_records s ON s.authorization_id = a.id AND s.type = 'SALE'
                        WHERE a.acquirer_id = ? AND a.acquirer_message_id = ?
                        """,
                        (rs, rowNum) -> new Authorization(
                                rs.getObject("id", UUID.class),
                                rs.getObject("issuer_id", UUID.class),
                                rs.getString("response_code"),
                                rs.getLong("amount_minor"),
                                rs.getString("currency"),
                                rs.getBoolean("reversed"),
                                rs.getObject("cleared_minor") != null,
                                rs.getLong("cleared_minor"),
                                rs.getLong("refunded_minor")),
                        acquirerId,
                        messageId)
                .stream()
                .findFirst();
    }

    UUID insertIssuerBatch(UUID issuerId, UUID clearingBatchId, Instant now) {
        return jdbc.queryForObject(
                """
                INSERT INTO issuer_clearing_batches (issuer_id, clearing_batch_id, next_attempt_at, created_at)
                VALUES (?, ?, ?, ?) RETURNING id
                """, UUID.class, issuerId, clearingBatchId, Timestamp.from(now), Timestamp.from(now));
    }

    UUID insertRecord(
            UUID clearingBatchId,
            UUID issuerBatchId,
            Authorization authorization,
            UUID acquirerId,
            String recordId,
            long amountMinor,
            String type,
            Instant now) {
        return jdbc.queryForObject(
                """
                INSERT INTO clearing_records (clearing_batch_id, issuer_batch_id, authorization_id, acquirer_id,
                    acquirer_record_id, issuer_id, amount_minor, currency, type, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id
                """,
                UUID.class,
                clearingBatchId,
                issuerBatchId,
                authorization.id(),
                acquirerId,
                recordId,
                authorization.issuerId(),
                amountMinor,
                authorization.currency(),
                type,
                Timestamp.from(now));
    }

    record DueBatch(UUID id, String issuerCode, int attempts) {}

    /**
     * Claims due issuer batches with a lease, as the reversal outbox does (ADR 0023). A batch waits while
     * the issuer hasn't applied the advice of a stand-in payment in it (ADR 0045): clearing must find the
     * hold the advice makes.
     */
    List<DueBatch> claimDue(Instant now, Instant leaseUntil, int limit) {
        return jdbc.query(
                """
                UPDATE issuer_clearing_batches b SET next_attempt_at = ?, attempts = b.attempts + 1
                FROM members m
                WHERE m.id = b.issuer_id AND b.id IN (
                    SELECT ib.id FROM issuer_clearing_batches ib
                    WHERE ib.status = 'PENDING' AND ib.next_attempt_at <= ?
                      AND NOT EXISTS (SELECT 1 FROM clearing_records r
                          JOIN issuer_advice_outbox o ON o.authorization_id = r.authorization_id
                          WHERE r.issuer_batch_id = ib.id AND o.status = 'PENDING')
                    ORDER BY ib.next_attempt_at LIMIT ? FOR UPDATE OF ib SKIP LOCKED)
                RETURNING b.id, m.code, b.attempts
                """,
                (rs, rowNum) ->
                        new DueBatch(rs.getObject("id", UUID.class), rs.getString("code"), rs.getInt("attempts")),
                Timestamp.from(leaseUntil),
                Timestamp.from(now),
                limit);
    }

    /** The records of one issuer batch, as the issuer interface sends them. */
    List<IssuerClient.ClearingRecord> records(UUID issuerBatchId) {
        return jdbc.query(
                """
                SELECT c.id, c.authorization_id, a.authorization_code, c.amount_minor, c.currency, acq.code,
                    a.merchant_name, a.mcc, c.created_at, c.type
                FROM clearing_records c
                JOIN authorizations a ON a.id = c.authorization_id
                JOIN members acq ON acq.id = c.acquirer_id
                WHERE c.issuer_batch_id = ?
                ORDER BY c.id
                """,
                (rs, rowNum) -> new IssuerClient.ClearingRecord(
                        PublicId.encode(PublicId.CLEARING, rs.getObject("id", UUID.class)),
                        RoutingService.issuerMessageId(rs.getObject("authorization_id", UUID.class)),
                        rs.getString("authorization_code"),
                        rs.getLong("amount_minor"),
                        rs.getString("currency"),
                        rs.getString("code"),
                        rs.getString("merchant_name"),
                        rs.getString("mcc"),
                        rs.getTimestamp("created_at").toInstant(),
                        rs.getString("type")),
                issuerBatchId);
    }

    /** Fenced by the claim's attempt number: a worker whose lease lapsed changes nothing (C3 review). */
    void delivered(DueBatch claim, Instant now) {
        jdbc.update(
                "UPDATE issuer_clearing_batches SET status = 'DELIVERED', delivered_at = ? WHERE id = ? AND status = 'PENDING' AND attempts = ?",
                Timestamp.from(now),
                claim.id(),
                claim.attempts());
    }

    void retryAt(DueBatch claim, Instant at) {
        jdbc.update(
                "UPDATE issuer_clearing_batches SET next_attempt_at = ? WHERE id = ? AND status = 'PENDING' AND attempts = ?",
                Timestamp.from(at),
                claim.id(),
                claim.attempts());
    }
}
