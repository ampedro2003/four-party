package dev.fourparty.processor.terminal;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
class SavedCardRepository {

    private final JdbcTemplate jdbc;

    SavedCardRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The card a payment saved: at most one, so a retried save finds it instead of adding another. */
    Optional<SavedCard> findByPayment(UUID paymentId) {
        return jdbc
                .query("SELECT * FROM saved_cards WHERE payment_id = ?", SavedCardRepository::card, paymentId)
                .stream()
                .findFirst();
    }

    Optional<SavedCard> find(UUID id) {
        return jdbc.query("SELECT * FROM saved_cards WHERE id = ?", SavedCardRepository::card, id).stream()
                .findFirst();
    }

    List<SavedCard> active(UUID merchantId, String customerRef) {
        return jdbc.query("""
                SELECT * FROM saved_cards WHERE merchant_id = ? AND customer_ref = ? AND status = 'ACTIVE'
                ORDER BY created_at DESC, id DESC
                LIMIT 50
                """, SavedCardRepository::card, merchantId, customerRef);
    }

    /** Inserts it unless this payment already saved a card; the card either way. */
    SavedCard insert(
            UUID merchantId,
            String customerRef,
            String networkTokenId,
            String token,
            String last4,
            int expMonth,
            int expYear,
            UUID paymentId,
            Instant now) {
        jdbc.update(
                """
                INSERT INTO saved_cards (merchant_id, customer_ref, network_token_id, token, card_last4, exp_month,
                    exp_year, payment_id, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (payment_id) DO NOTHING
                """,
                merchantId,
                customerRef,
                networkTokenId,
                token,
                last4,
                expMonth,
                expYear,
                paymentId,
                Timestamp.from(now));
        return findByPayment(paymentId).orElseThrow();
    }

    /** ACTIVE → DELETED; false if it already was. */
    boolean delete(UUID id, Instant now) {
        return jdbc.update(
                        "UPDATE saved_cards SET status = 'DELETED', deleted_at = ? WHERE id = ? AND status = 'ACTIVE'",
                        Timestamp.from(now),
                        id)
                == 1;
    }

    private static SavedCard card(ResultSet rs, int rowNum) throws SQLException {
        return new SavedCard(
                rs.getObject("id", UUID.class),
                rs.getObject("merchant_id", UUID.class),
                rs.getString("customer_ref"),
                rs.getString("network_token_id"),
                rs.getString("token"),
                rs.getString("card_last4"),
                rs.getInt("exp_month"),
                rs.getInt("exp_year"),
                rs.getString("status"),
                rs.getTimestamp("created_at").toInstant());
    }
}
