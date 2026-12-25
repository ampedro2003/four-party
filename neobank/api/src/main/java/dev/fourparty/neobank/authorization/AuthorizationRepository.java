package dev.fourparty.neobank.authorization;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Authorization messages and reversals (V9; N4 design, "Data"). JdbcTemplate, as for all money code. */
@Repository
public class AuthorizationRepository {

    private static final String COLUMNS = "id, message_id, request_hash, card_id, account_id, amount_minor, currency,"
            + " merchant_name, response_code, authorization_code, status, hold_transaction_id, created_at,"
            + " clearing_transaction_id";

    private final JdbcTemplate jdbc;

    public AuthorizationRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Serializes everything about one message id until the transaction ends: an authorization with its
     * own duplicate, and with its reversal (which takes the same lock on the original's id).
     */
    void lockMessage(String messageId) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", rs -> {}, "authorization:" + messageId);
    }

    Optional<Authorization> find(String messageId) {
        return jdbc
                .query(
                        "SELECT " + COLUMNS + " FROM card_authorizations WHERE message_id = ?",
                        AuthorizationRepository::authorization,
                        messageId)
                .stream()
                .findFirst();
    }

    boolean reversalExists(String originalMessageId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM card_reversals WHERE original_message_id = ?)",
                Boolean.class,
                originalMessageId));
    }

    /**
     * What a card spent since a moment, for the daily limit's "spent today": what is still held, plus what
     * cleared (at the cleared amount). Clearing a payment doesn't give its share of the limit back; only a
     * release (reversal, expiry) does.
     */
    long approvedSince(UUID cardId, Instant since) {
        Long total = jdbc.queryForObject("""
                SELECT coalesce(sum(CASE status WHEN 'CLEARED' THEN cleared_amount_minor ELSE amount_minor END), 0)
                FROM card_authorizations
                WHERE card_id = ? AND status IN ('APPROVED', 'CLEARED') AND created_at >= ?
                """, Long.class, cardId, Timestamp.from(since));
        return total == null ? 0 : total;
    }

    record NewAuthorization(
            String messageId,
            String requestHash,
            String stan,
            String rrn,
            String acquirerId,
            UUID cardId,
            UUID accountId,
            long amountMinor,
            String currency,
            String mcc,
            String merchantName,
            String merchantCity,
            String merchantCountry,
            String entryMode,
            String responseCode,
            String authorizationCode,
            UUID holdTransactionId,
            Instant now) {}

    void insert(NewAuthorization a) {
        jdbc.update(
                """
                INSERT INTO card_authorizations (message_id, request_hash, stan, rrn, acquirer_id, card_id, account_id,
                    amount_minor, currency, mcc, merchant_name, merchant_city, merchant_country, entry_mode,
                    response_code, authorization_code, status, hold_transaction_id, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                a.messageId(),
                a.requestHash(),
                a.stan(),
                a.rrn(),
                a.acquirerId(),
                a.cardId(),
                a.accountId(),
                a.amountMinor(),
                a.currency(),
                a.mcc(),
                a.merchantName(),
                a.merchantCity(),
                a.merchantCountry(),
                a.entryMode(),
                a.responseCode(),
                a.authorizationCode(),
                a.responseCode().equals("00") ? "APPROVED" : "DECLINED",
                a.holdTransactionId(),
                Timestamp.from(a.now()));
    }

    /** What an advice did when it was first applied (ADR 0045), if it came before. */
    Optional<String> adviceOutcome(String adviceMessageId) {
        return jdbc
                .queryForList("SELECT outcome FROM card_advices WHERE message_id = ?", String.class, adviceMessageId)
                .stream()
                .findFirst();
    }

    void insertAdvice(String adviceMessageId, String originalMessageId, String outcome, Instant now) {
        jdbc.update(
                "INSERT INTO card_advices (message_id, original_message_id, outcome, received_at) VALUES (?, ?, ?, ?)",
                adviceMessageId,
                originalMessageId,
                outcome,
                Timestamp.from(now));
    }

    /** Marks an authorization as approved by the network on Cais's behalf (ADR 0045). */
    void markStandIn(String messageId) {
        jdbc.update("UPDATE card_authorizations SET stand_in = true WHERE message_id = ?", messageId);
    }

    /**
     * A declined authorization the network approved anyway, because Cais's answer never reached it:
     * DECLINED → APPROVED with the hold the advice made, guarded (ADR 0045).
     */
    int approveDeclined(UUID id, UUID cardId, UUID accountId, String authorizationCode, UUID holdTransactionId) {
        return jdbc.update("""
                UPDATE card_authorizations SET status = 'APPROVED', response_code = '00', authorization_code = ?,
                    hold_transaction_id = ?, card_id = ?, account_id = ?, stand_in = true
                WHERE id = ? AND status = 'DECLINED'
                """, authorizationCode, holdTransactionId, cardId, accountId, id);
    }

    /** Returns false if this authorization was already reversed (a repeated reversal). */
    boolean insertReversal(String originalMessageId, String messageId, String reason, Instant now) {
        return jdbc.update("""
                        INSERT INTO card_reversals (original_message_id, message_id, reason, received_at)
                        VALUES (?, ?, ?, ?) ON CONFLICT (original_message_id) DO NOTHING
                        """, originalMessageId, messageId, reason, Timestamp.from(now)) == 1;
    }

    /** APPROVED → REVERSED, guarded: returns 0 if it isn't APPROVED any more. */
    int markReversed(UUID id, UUID releaseTransactionId, Instant now) {
        return jdbc.update("""
                UPDATE card_authorizations SET status = 'REVERSED', release_transaction_id = ?, reversed_at = ?
                WHERE id = ? AND status = 'APPROVED'
                """, releaseTransactionId, Timestamp.from(now), id);
    }

    /** APPROVED → EXPIRED with the release posted (N5), guarded like a reversal. */
    int markExpired(UUID id, UUID releaseTransactionId, Instant now) {
        return jdbc.update("""
                UPDATE card_authorizations SET status = 'EXPIRED', release_transaction_id = ?, reversed_at = ?
                WHERE id = ? AND status = 'APPROVED'
                """, releaseTransactionId, Timestamp.from(now), id);
    }

    /** APPROVED → CLEARED: the hold became a debit, and the uncaptured rest (if any) was released. */
    int markClearedFromHold(
            UUID id, long amountMinor, UUID clearingTransactionId, UUID releaseTransactionId, Instant now) {
        return jdbc.update("""
                UPDATE card_authorizations SET status = 'CLEARED', cleared_amount_minor = ?, clearing_transaction_id = ?,
                    release_transaction_id = ?, cleared_at = ?
                WHERE id = ? AND status = 'APPROVED'
                """, amountMinor, clearingTransactionId, releaseTransactionId, Timestamp.from(now), id);
    }

    /** A released (REVERSED or EXPIRED) authorization cleared late: it keeps its status (N5). */
    int markClearedLate(UUID id, long amountMinor, UUID clearingTransactionId, Instant now) {
        return jdbc.update("""
                UPDATE card_authorizations SET cleared_amount_minor = ?, clearing_transaction_id = ?, cleared_at = ?
                WHERE id = ? AND status IN ('REVERSED', 'EXPIRED') AND clearing_transaction_id IS NULL
                """, amountMinor, clearingTransactionId, Timestamp.from(now), id);
    }

    /** Message ids of APPROVED authorizations older than the cutoff: candidates for hold expiry. */
    List<String> approvedBefore(Instant cutoff, int limit) {
        return jdbc.queryForList(
                "SELECT message_id FROM card_authorizations WHERE status = 'APPROVED' AND created_at < ? ORDER BY created_at LIMIT ?",
                String.class,
                Timestamp.from(cutoff),
                limit);
    }

    boolean accountClosed(UUID accountId) {
        return Boolean.TRUE.equals(
                jdbc.queryForObject("SELECT status = 'CLOSED' FROM accounts WHERE id = ?", Boolean.class, accountId));
    }

    boolean clearingExists(String clearingId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM card_clearings WHERE clearing_id = ?)", Boolean.class, clearingId));
    }

    void insertClearing(
            String clearingId,
            String batchId,
            String originalMessageId,
            UUID authorizationId,
            long amountMinor,
            String currency,
            String outcome,
            Instant now) {
        insertClearing(
                clearingId,
                batchId,
                originalMessageId,
                authorizationId,
                amountMinor,
                currency,
                outcome,
                "SALE",
                null,
                now);
    }

    void insertClearing(
            String clearingId,
            String batchId,
            String originalMessageId,
            UUID authorizationId,
            long amountMinor,
            String currency,
            String outcome,
            String type,
            UUID transactionId,
            Instant now) {
        jdbc.update(
                """
                INSERT INTO card_clearings (clearing_id, batch_id, original_message_id, authorization_id, amount_minor,
                    currency, outcome, type, transaction_id, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                clearingId,
                batchId,
                originalMessageId,
                authorizationId,
                amountMinor,
                currency,
                outcome,
                type,
                transactionId,
                Timestamp.from(now));
    }

    /** What a cleared authorization's sale was for, and what was refunded on it since (ADR 0033). */
    record Refundable(long clearedMinor, long refundedMinor) {}

    Optional<Refundable> refundable(UUID authorizationId) {
        return jdbc.query("""
                        SELECT a.cleared_amount_minor,
                            (SELECT coalesce(sum(c.amount_minor), 0) FROM card_clearings c
                             WHERE c.authorization_id = a.id AND c.type = 'REFUND' AND c.outcome <> 'UNMATCHED')
                        FROM card_authorizations a
                        WHERE a.id = ? AND a.clearing_transaction_id IS NOT NULL
                        """, (rs, n) -> new Refundable(rs.getLong(1), rs.getLong(2)), authorizationId).stream()
                .findFirst();
    }

    private static Authorization authorization(ResultSet rs, int rowNum) throws SQLException {
        return new Authorization(
                rs.getObject("id", UUID.class),
                rs.getString("message_id"),
                rs.getString("request_hash"),
                rs.getObject("card_id", UUID.class),
                rs.getObject("account_id", UUID.class),
                rs.getLong("amount_minor"),
                rs.getString("currency"),
                rs.getString("merchant_name"),
                rs.getString("response_code"),
                rs.getString("authorization_code"),
                rs.getString("status"),
                rs.getObject("hold_transaction_id", UUID.class),
                rs.getTimestamp("created_at").toInstant(),
                rs.getObject("clearing_transaction_id", UUID.class));
    }
}
