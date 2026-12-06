package dev.fourparty.neobank.card;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Finds an issued card by its number for the authorizer (N4), through the lookup hash only: nothing here
 * decrypts a stored number (ADR 0018). The card row is locked until the caller's transaction ends, so
 * two payments on one card are checked against the daily limit one after the other.
 */
@Component
public class CardLookup {

    private final CardRepository cards;
    private final CardSecrets secrets;
    private final JdbcTemplate jdbc;

    public CardLookup(CardRepository cards, CardSecrets secrets, JdbcTemplate jdbc) {
        this.cards = cards;
        this.secrets = secrets;
        this.jdbc = jdbc;
    }

    /** The lookup hash of a number, which the authorizer also uses in place of the number itself. */
    public String hash(String pan) {
        return secrets.hash(pan);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<CardAuthorizationView> lockByPan(String pan) {
        return cards.lockByHash(secrets.hash(pan))
                .map(card -> jdbc.queryForObject(
                        """
                SELECT u.status AS user_status, a.status AS account_status, a.currency
                FROM users u JOIN accounts a ON a.id = ? WHERE u.id = ?
                """,
                        (rs, rowNum) -> new CardAuthorizationView(
                                card,
                                rs.getString("user_status"),
                                rs.getString("account_status"),
                                rs.getString("currency")),
                        card.accountId(),
                        card.userId()));
    }

    /** Compares in constant time, so the response time doesn't tell how many digits were right. */
    public boolean cvvMatches(String pan, int expMonth, int expYear, String cvv) {
        String expected = secrets.cvv(pan, expMonth, expYear);
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.US_ASCII), cvv.getBytes(StandardCharsets.US_ASCII));
    }
}
