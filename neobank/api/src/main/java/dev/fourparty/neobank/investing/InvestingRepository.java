package dev.fourparty.neobank.investing;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository
class InvestingRepository {

    record Quote(
            UUID id,
            UUID userId,
            UUID accountId,
            String currency,
            String asset,
            String side,
            BigDecimal quantity,
            BigDecimal price,
            BigDecimal midPrice,
            long amountMinor,
            Instant expiresAt,
            Instant executedAt,
            UUID transactionId,
            Instant createdAt) {}

    record Holding(String asset, BigDecimal quantity) {}

    private static final RowMapper<Quote> QUOTE = (rs, n) -> new Quote(
            rs.getObject("id", UUID.class),
            rs.getObject("user_id", UUID.class),
            rs.getObject("account_id", UUID.class),
            rs.getString("currency"),
            rs.getString("asset"),
            rs.getString("side"),
            rs.getBigDecimal("quantity").stripTrailingZeros(),
            rs.getBigDecimal("price"),
            rs.getBigDecimal("mid_price"),
            rs.getLong("amount_minor"),
            rs.getTimestamp("expires_at").toInstant(),
            rs.getTimestamp("executed_at") == null
                    ? null
                    : rs.getTimestamp("executed_at").toInstant(),
            rs.getObject("transaction_id", UUID.class),
            rs.getTimestamp("created_at").toInstant());

    private final JdbcTemplate jdbc;

    InvestingRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Quote insert(Quote q) {
        UUID id = jdbc.queryForObject(
                """
                INSERT INTO investment_quotes (user_id, account_id, currency, asset, side, quantity, price,
                    mid_price, amount_minor, expires_at, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id
                """,
                UUID.class,
                q.userId(),
                q.accountId(),
                q.currency(),
                q.asset(),
                q.side(),
                q.quantity(),
                q.price(),
                q.midPrice(),
                q.amountMinor(),
                Timestamp.from(q.expiresAt()),
                Timestamp.from(q.createdAt()));
        return find(id).orElseThrow();
    }

    Optional<Quote> find(UUID id) {
        return jdbc.query("SELECT * FROM investment_quotes WHERE id = ?", QUOTE, id).stream()
                .findFirst();
    }

    /** The user's quote, locked until commit: two executions of one quote take turns. */
    Optional<Quote> lock(UUID id, UUID userId) {
        return jdbc
                .query("SELECT * FROM investment_quotes WHERE id = ? AND user_id = ? FOR UPDATE", QUOTE, id, userId)
                .stream()
                .findFirst();
    }

    /** Marks it executed (with its ledger transaction, if money moved); false if it already was. */
    boolean execute(UUID id, UUID transactionId, Instant now) {
        return jdbc.update(
                        "UPDATE investment_quotes SET executed_at = ?, transaction_id = ? WHERE id = ? AND executed_at IS NULL",
                        Timestamp.from(now),
                        transactionId,
                        id)
                == 1;
    }

    /** The user's executed orders, newest first. */
    List<Quote> executed(UUID userId, int limit) {
        return jdbc.query(
                "SELECT * FROM investment_quotes WHERE user_id = ? AND executed_at IS NOT NULL"
                        + " ORDER BY executed_at DESC, id DESC LIMIT ?",
                QUOTE,
                userId,
                limit);
    }

    BigDecimal held(UUID userId, String asset) {
        List<BigDecimal> found = jdbc.queryForList(
                "SELECT quantity FROM holdings WHERE user_id = ? AND asset = ?", BigDecimal.class, userId, asset);
        return found.isEmpty() ? BigDecimal.ZERO : found.getFirst().stripTrailingZeros();
    }

    List<Holding> holdings(UUID userId) {
        return jdbc.query(
                "SELECT asset, quantity FROM holdings WHERE user_id = ? AND quantity > 0 ORDER BY asset",
                (rs, n) -> new Holding(
                        rs.getString("asset"), rs.getBigDecimal("quantity").stripTrailingZeros()),
                userId);
    }

    void add(UUID userId, String asset, BigDecimal quantity, Instant now) {
        jdbc.update("""
                INSERT INTO holdings (user_id, asset, quantity, updated_at) VALUES (?, ?, ?, ?)
                ON CONFLICT (user_id, asset)
                DO UPDATE SET quantity = holdings.quantity + EXCLUDED.quantity, updated_at = EXCLUDED.updated_at
                """, userId, asset, quantity, Timestamp.from(now));
    }

    /** Takes {@code quantity} out of the holding if it is there; false (nothing changed) if it isn't. */
    boolean take(UUID userId, String asset, BigDecimal quantity, Instant now) {
        return jdbc.update(
                        "UPDATE holdings SET quantity = quantity - ?, updated_at = ?"
                                + " WHERE user_id = ? AND asset = ? AND quantity >= ?",
                        quantity,
                        Timestamp.from(now),
                        userId,
                        asset,
                        quantity)
                == 1;
    }
}
