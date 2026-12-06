package dev.fourparty.neobank.rail.fake;

import dev.fourparty.neobank.rail.CardProvider;
import dev.fourparty.neobank.rail.RailTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * The fake card provider (ADR 0015). Its state is in {@code fake_card_tokens} and {@code fake_card_charges},
 * which nothing else touches. Outcomes come from the card's last four digits, as in payment providers'
 * test modes (N2 design, "Rails and their fakes"):
 *
 * <ul>
 *   <li>{@code 0341}: tokenizing is refused ({@code CARD_INVALID});
 *   <li>{@code 0002}: every charge is declined at once ({@code CARD_DECLINED});
 *   <li>{@code 9995}: a charge is accepted, then declined when its time comes ({@code CARD_INSUFFICIENT_FUNDS});
 *   <li>anything else (such as {@code 4242}): accepted, then approved after {@code approveDelay};
 *   <li>an amount ending in 13 cents: the charge is recorded but the answer is "lost" once (a timeout).
 * </ul>
 *
 * Only VISA (starts with 4) and Mastercard (51–55, 2221–2720) are accepted. The provider keeps the last
 * four digits (enough for its magic values) and never the whole number, so the database holds no card
 * number anywhere (ADR 0016). Every statement runs on its own, like a remote system.
 */
@Component
public class FakeCardProvider implements CardProvider {

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final FakeCardProperties properties;

    public FakeCardProvider(JdbcTemplate jdbc, Clock clock, FakeCardProperties properties) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.properties = properties;
    }

    @Override
    public TokenizeResult tokenize(String number, int expMonth, int expYear, String cvv) {
        String brand = brand(number);
        if (brand == null) {
            return new TokenizeResult.Refused("CARD_NOT_SUPPORTED");
        }
        String last4 = number.substring(number.length() - 4);
        if (last4.equals("0341")) {
            return new TokenizeResult.Refused("CARD_INVALID");
        }
        String token = "tok_" + UUID.randomUUID().toString().replace("-", "");
        jdbc.update(
                "INSERT INTO fake_card_tokens (token, last4, created_at) VALUES (?, ?, ?)",
                token,
                last4,
                Timestamp.from(clock.instant()));
        return new TokenizeResult.Tokenized(token, fingerprint(number), brand, last4);
    }

    @Override
    public ChargeResult charge(String idempotencyKey, String token, long amountMinor, String currency) {
        List<String> last4 =
                jdbc.queryForList("SELECT last4 FROM fake_card_tokens WHERE token = ?", String.class, token);
        Instant now = clock.instant();
        boolean declinedNow = last4.isEmpty() || last4.getFirst().equals("0002");
        String failure = last4.isEmpty() ? "CARD_INVALID" : "CARD_DECLINED";

        // ON CONFLICT DO NOTHING: a repeated key changes nothing, and the first charge is answered below.
        int inserted = jdbc.update(
                """
                INSERT INTO fake_card_charges
                    (idempotency_key, token, amount_minor, currency, status, failure_code, approve_at, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (idempotency_key) DO NOTHING
                """,
                idempotencyKey,
                token,
                amountMinor,
                currency,
                declinedNow ? "DECLINED" : "PENDING",
                declinedNow ? failure : null,
                declinedNow ? null : Timestamp.from(now.plus(properties.approveDelay())),
                Timestamp.from(now));

        if (inserted == 1 && amountMinor % 100 == 13) {
            throw new RailTimeoutException("Fake card provider: no answer (magic amount ending in .13)");
        }
        Charge charge =
                charge(idempotencyKey).orElseThrow(() -> new IllegalStateException("Charge just recorded is missing"));
        return charge.state() == ChargeState.DECLINED
                ? new ChargeResult.Declined(charge.failureCode())
                : new ChargeResult.Accepted(charge.reference());
    }

    @Override
    public Optional<Charge> charge(String idempotencyKey) {
        // Move time forward for this charge: PENDING → APPROVED, or DECLINED for a card ending 9995.
        jdbc.update("""
                UPDATE fake_card_charges c
                SET status = CASE WHEN t.last4 = '9995' THEN 'DECLINED' ELSE 'APPROVED' END,
                    failure_code = CASE WHEN t.last4 = '9995' THEN 'CARD_INSUFFICIENT_FUNDS' END
                FROM fake_card_tokens t
                WHERE t.token = c.token AND c.idempotency_key = ? AND c.status = 'PENDING' AND c.approve_at <= ?
                """, idempotencyKey, Timestamp.from(clock.instant()));
        return jdbc
                .query(
                        "SELECT id, status, failure_code FROM fake_card_charges WHERE idempotency_key = ?",
                        (rs, rowNum) -> new Charge(
                                rs.getObject("id", UUID.class).toString(),
                                ChargeState.valueOf(rs.getString("status")),
                                rs.getString("failure_code")),
                        idempotencyKey)
                .stream()
                .findFirst();
    }

    @Override
    public boolean cancel(String idempotencyKey) {
        // A DECLINED placeholder holds the key, so a late charge with it finds it (ON CONFLICT) and is refused.
        jdbc.update("""
                INSERT INTO fake_card_charges
                    (idempotency_key, token, amount_minor, currency, status, failure_code, created_at)
                VALUES (?, '', 0, 'EUR', 'DECLINED', 'CANCELLED', ?)
                ON CONFLICT (idempotency_key) DO NOTHING
                """, idempotencyKey, Timestamp.from(clock.instant()));
        return charge(idempotencyKey)
                .map(charge -> charge.state() == ChargeState.DECLINED)
                .orElseThrow(() -> new IllegalStateException("Cancelled charge is missing"));
    }

    private static String brand(String number) {
        if (number.startsWith("4")) {
            return "VISA";
        }
        int two = Integer.parseInt(number.substring(0, 2));
        int four = Integer.parseInt(number.substring(0, 4));
        if ((two >= 51 && two <= 55) || (four >= 2221 && four <= 2720)) {
            return "MASTERCARD";
        }
        return null;
    }

    private String fingerprint(String number) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(properties.fingerprintSecret().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(number.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
