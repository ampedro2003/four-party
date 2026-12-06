package dev.fourparty.neobank.card;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Cards through JdbcTemplate. Unlike most creates and reads (ADR 0004: JPA), cards hold a bytea and a
 * text[] and every change is a guarded update (ADR 0008), so plain SQL is simpler to read here (N3 design).
 * Every change is guarded by owner and by "not cancelled": zero rows means not theirs, or cancelled.
 */
@Repository
public class CardRepository {

    private static final String COLUMNS =
            "id, user_id, account_id, last4, exp_month, exp_year, name, status, per_payment_limit_minor,"
                    + " daily_limit_minor, blocked_categories, created_at, updated_at,"
                    + " (SELECT a.currency FROM accounts a WHERE a.id = cards.account_id) AS currency";

    private final JdbcTemplate jdbc;

    public CardRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Locks the user's row until the transaction ends and returns their status. FOR NO KEY UPDATE
     * serializes "issue a card" per user (so the limit of three holds under parallel requests) without
     * blocking inserts that reference the user.
     */
    Optional<String> lockUser(UUID userId) {
        return jdbc
                .query(
                        "SELECT status FROM users WHERE id = ? FOR NO KEY UPDATE",
                        (rs, rowNum) -> rs.getString(1),
                        userId)
                .stream()
                .findFirst();
    }

    /** Returns false if the lookup hash is taken (another card has this number): the caller draws again. */
    boolean insert(
            UUID id,
            UUID userId,
            UUID accountId,
            byte[] panCiphertext,
            String panHash,
            String last4,
            int expMonth,
            int expYear,
            String name,
            long perPaymentLimit,
            long dailyLimit,
            Instant now) {
        return jdbc.update(
                        """
                        INSERT INTO cards (id, user_id, account_id, pan_ciphertext, pan_hash, last4, exp_month,
                            exp_year, name, status, per_payment_limit_minor, daily_limit_minor, created_at, updated_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'ACTIVE', ?, ?, ?, ?)
                        ON CONFLICT (pan_hash) DO NOTHING
                        """,
                        id,
                        userId,
                        accountId,
                        panCiphertext,
                        panHash,
                        last4,
                        expMonth,
                        expYear,
                        name,
                        perPaymentLimit,
                        dailyLimit,
                        Timestamp.from(now),
                        Timestamp.from(now))
                == 1;
    }

    List<Card> findOpen(UUID userId) {
        return jdbc.query(
                "SELECT " + COLUMNS + " FROM cards WHERE user_id = ? AND status <> 'CANCELLED' ORDER BY created_at",
                CardRepository::card,
                userId);
    }

    long countOpen(UUID userId) {
        Long count = jdbc.queryForObject(
                "SELECT count(*) FROM cards WHERE user_id = ? AND status <> 'CANCELLED'", Long.class, userId);
        return count == null ? 0 : count;
    }

    /** One of this user's cards in any status; someone else's is empty ("not found"). */
    Optional<Card> findOwned(UUID userId, UUID id) {
        return jdbc
                .query(
                        "SELECT " + COLUMNS + " FROM cards WHERE id = ? AND user_id = ?",
                        CardRepository::card,
                        id,
                        userId)
                .stream()
                .findFirst();
    }

    /** The card, locked until the transaction ends: PATCH reads, merges and writes without losing updates. */
    Optional<Card> lockOwned(UUID userId, UUID id) {
        return jdbc
                .query(
                        "SELECT " + COLUMNS + " FROM cards WHERE id = ? AND user_id = ? FOR NO KEY UPDATE",
                        CardRepository::card,
                        id,
                        userId)
                .stream()
                .findFirst();
    }

    /** By lookup hash, locked for the caller's transaction (N4: the authorizer). */
    Optional<Card> lockByHash(String panHash) {
        return jdbc
                .query(
                        "SELECT " + COLUMNS + " FROM cards WHERE pan_hash = ? FOR NO KEY UPDATE",
                        CardRepository::card,
                        panHash)
                .stream()
                .findFirst();
    }

    Optional<byte[]> panCiphertext(UUID userId, UUID id) {
        return jdbc
                .query(
                        "SELECT pan_ciphertext FROM cards WHERE id = ? AND user_id = ? AND status <> 'CANCELLED'",
                        (rs, rowNum) -> rs.getBytes(1),
                        id,
                        userId)
                .stream()
                .findFirst();
    }

    /** ACTIVE ⇄ FROZEN. Setting the status it already has succeeds too (naturally idempotent). */
    int setStatus(UUID userId, UUID id, String status, Instant now) {
        return jdbc.update(
                "UPDATE cards SET status = ?, updated_at = ? WHERE id = ? AND user_id = ? AND status <> 'CANCELLED'",
                status,
                Timestamp.from(now),
                id,
                userId);
    }

    int cancel(UUID userId, UUID id, Instant now) {
        return jdbc.update("""
                UPDATE cards SET status = 'CANCELLED', cancelled_at = ?, updated_at = ?
                WHERE id = ? AND user_id = ? AND status <> 'CANCELLED'
                """, Timestamp.from(now), Timestamp.from(now), id, userId);
    }

    int cancelAll(UUID userId, Instant now) {
        return jdbc.update("""
                UPDATE cards SET status = 'CANCELLED', cancelled_at = ?, updated_at = ?
                WHERE user_id = ? AND status <> 'CANCELLED'
                """, Timestamp.from(now), Timestamp.from(now), userId);
    }

    int updateSettings(
            UUID userId,
            UUID id,
            String name,
            long perPaymentLimit,
            long dailyLimit,
            List<MerchantCategory> blocked,
            Instant now) {
        return jdbc.update(connection -> {
            var statement = connection.prepareStatement("""
                            UPDATE cards SET name = ?, per_payment_limit_minor = ?, daily_limit_minor = ?,
                                blocked_categories = ?, updated_at = ?
                            WHERE id = ? AND user_id = ? AND status <> 'CANCELLED'
                            """);
            statement.setString(1, name);
            statement.setLong(2, perPaymentLimit);
            statement.setLong(3, dailyLimit);
            statement.setArray(
                    4,
                    connection.createArrayOf(
                            "text", blocked.stream().map(Enum::name).toArray()));
            statement.setTimestamp(5, Timestamp.from(now));
            statement.setObject(6, id);
            statement.setObject(7, userId);
            return statement;
        });
    }

    private static Card card(ResultSet rs, int rowNum) throws SQLException {
        Array blocked = rs.getArray("blocked_categories");
        return new Card(
                rs.getObject("id", UUID.class),
                rs.getObject("user_id", UUID.class),
                rs.getObject("account_id", UUID.class),
                rs.getString("last4"),
                rs.getInt("exp_month"),
                rs.getInt("exp_year"),
                rs.getString("name"),
                rs.getString("status"),
                rs.getLong("per_payment_limit_minor"),
                rs.getLong("daily_limit_minor"),
                Arrays.stream((String[]) blocked.getArray())
                        .map(MerchantCategory::valueOf)
                        .sorted()
                        .toList(),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant(),
                rs.getString("currency"));
    }
}
