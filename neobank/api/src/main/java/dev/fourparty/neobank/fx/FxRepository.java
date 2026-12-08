package dev.fourparty.neobank.fx;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository
class FxRepository {

    record Quote(
            UUID id,
            UUID userId,
            UUID fromAccountId,
            UUID toAccountId,
            String sellCurrency,
            String buyCurrency,
            long sellAmountMinor,
            long buyAmountMinor,
            BigDecimal rate,
            BigDecimal midRate,
            Instant expiresAt,
            UUID transactionId,
            Instant createdAt) {}

    private static final RowMapper<Quote> QUOTE = (rs, n) -> new Quote(
            rs.getObject("id", UUID.class),
            rs.getObject("user_id", UUID.class),
            rs.getObject("from_account_id", UUID.class),
            rs.getObject("to_account_id", UUID.class),
            rs.getString("sell_currency"),
            rs.getString("buy_currency"),
            rs.getLong("sell_amount_minor"),
            rs.getLong("buy_amount_minor"),
            rs.getBigDecimal("rate"),
            rs.getBigDecimal("mid_rate"),
            rs.getTimestamp("expires_at").toInstant(),
            rs.getObject("transaction_id", UUID.class),
            rs.getTimestamp("created_at").toInstant());

    private final JdbcTemplate jdbc;

    FxRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Quote insert(Quote q) {
        UUID id = jdbc.queryForObject(
                """
                INSERT INTO fx_quotes (user_id, from_account_id, to_account_id, sell_currency, buy_currency,
                    sell_amount_minor, buy_amount_minor, rate, mid_rate, expires_at, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id
                """,
                UUID.class,
                q.userId(),
                q.fromAccountId(),
                q.toAccountId(),
                q.sellCurrency(),
                q.buyCurrency(),
                q.sellAmountMinor(),
                q.buyAmountMinor(),
                q.rate(),
                q.midRate(),
                Timestamp.from(q.expiresAt()),
                Timestamp.from(q.createdAt()));
        return find(id).orElseThrow();
    }

    Optional<Quote> find(UUID id) {
        return jdbc.query("SELECT * FROM fx_quotes WHERE id = ?", QUOTE, id).stream()
                .findFirst();
    }

    /** The user's quote, locked until commit: two exchanges of one quote take turns. */
    Optional<Quote> lock(UUID id, UUID userId) {
        return jdbc.query("SELECT * FROM fx_quotes WHERE id = ? AND user_id = ? FOR UPDATE", QUOTE, id, userId).stream()
                .findFirst();
    }

    /** Marks it used by this ledger transaction; false if it already was (the guard, not the check). */
    boolean use(UUID id, UUID transactionId, Instant now) {
        return jdbc.update(
                        "UPDATE fx_quotes SET transaction_id = ?, used_at = ? WHERE id = ? AND transaction_id IS NULL",
                        transactionId,
                        Timestamp.from(now),
                        id)
                == 1;
    }
}
