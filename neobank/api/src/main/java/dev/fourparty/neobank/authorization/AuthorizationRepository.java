package dev.fourparty.neobank.authorization;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Authorization messages and reversals (V9; N4 design, "Data"). JdbcTemplate, as for all money code. */
@Repository
public class AuthorizationRepository {

    private static final String COLUMNS = "id, message_id, request_hash, card_id, account_id, amount_minor, currency,"
            + " merchant_name, response_code, authorization_code, status, hold_transaction_id, created_at";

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

    /** A card's approved (still held) total since a moment: the daily limit's "spent today". */
    long approvedSince(UUID cardId, Instant since) {
        Long total = jdbc.queryForObject("""
                SELECT coalesce(sum(amount_minor), 0) FROM card_authorizations
                WHERE card_id = ? AND status = 'APPROVED' AND created_at >= ?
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
                rs.getTimestamp("created_at").toInstant());
    }
}
