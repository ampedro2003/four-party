package dev.fourparty.network.routing;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Issuers' stand-in limits, what the network approved for them, and the advice outbox (V8; ADR 0045). */
@Repository
public class StandInRepository {

    private final JdbcTemplate jdbc;

    public StandInRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** An issuer's stand-in limits: no row, no stand-in. */
    public record Parameters(
            String currency, long maxAmountMinor, long dailyAmountMinor, boolean cardNotPresent, Instant updatedAt) {}

    Optional<Parameters> find(UUID issuerId) {
        return jdbc
                .query(
                        """
                        SELECT currency, max_amount_minor, daily_amount_minor, card_not_present, updated_at
                        FROM stand_in_parameters WHERE issuer_id = ?
                        """,
                        (rs, rowNum) -> new Parameters(
                                rs.getString("currency"),
                                rs.getLong("max_amount_minor"),
                                rs.getLong("daily_amount_minor"),
                                rs.getBoolean("card_not_present"),
                                rs.getTimestamp("updated_at").toInstant()),
                        issuerId)
                .stream()
                .findFirst();
    }

    void put(UUID issuerId, Parameters p) {
        jdbc.update(
                """
                INSERT INTO stand_in_parameters (issuer_id, currency, max_amount_minor, daily_amount_minor,
                    card_not_present, updated_at)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT (issuer_id) DO UPDATE SET currency = excluded.currency,
                    max_amount_minor = excluded.max_amount_minor, daily_amount_minor = excluded.daily_amount_minor,
                    card_not_present = excluded.card_not_present, updated_at = excluded.updated_at
                """,
                issuerId,
                p.currency(),
                p.maxAmountMinor(),
                p.dailyAmountMinor(),
                p.cardNotPresent(),
                Timestamp.from(p.updatedAt()));
    }

    void delete(UUID issuerId) {
        jdbc.update("DELETE FROM stand_in_parameters WHERE issuer_id = ?", issuerId);
    }

    /** Serializes stand-in decisions for one card until the transaction ends, so two can't share a limit. */
    void lockCard(String cardKey) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", rs -> {}, "stand-in-card:" + cardKey);
    }

    /** Whether the issuer itself approved this card since a moment: the network knows the card is real. */
    boolean issuerApproved(UUID issuerId, String cardKey, Instant since) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM authorizations
                    WHERE card_key = ? AND response_code = '00' AND issuer_id = ? AND NOT stand_in AND created_at >= ?)
                """, Boolean.class, cardKey, issuerId, Timestamp.from(since)));
    }

    /** What the network approved on this card on the issuer's behalf since a moment. */
    long standInSince(String cardKey, Instant since) {
        Long total = jdbc.queryForObject("""
                SELECT coalesce(sum(amount_minor), 0) FROM authorizations
                WHERE card_key = ? AND response_code = '00' AND stand_in AND created_at >= ?
                """, Long.class, cardKey, Timestamp.from(since));
        return total == null ? 0 : total;
    }

    /** PENDING → ANSWERED 00 by the network, guarded like any final answer (ADR 0023). */
    int approve(UUID authorizationId, String authorizationCode, Instant now) {
        return jdbc.update("""
                UPDATE authorizations SET status = 'ANSWERED', response_code = '00', authorization_code = ?,
                    answered_at = ?, stand_in = true
                WHERE id = ? AND status = 'PENDING'
                """, authorizationCode, Timestamp.from(now), authorizationId);
    }

    void enqueueAdvice(UUID authorizationId, byte[] panCiphertext, AuthorizationRequest r, Instant now) {
        jdbc.update(
                """
                INSERT INTO issuer_advice_outbox (authorization_id, pan_ciphertext, exp_month, exp_year, stan, rrn,
                    entry_mode, merchant_city, merchant_country, next_attempt_at, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                authorizationId,
                panCiphertext,
                r.expMonth(),
                r.expYear(),
                r.stan(),
                r.rrn(),
                r.entryMode(),
                r.merchantCity(),
                r.merchantCountry(),
                Timestamp.from(now),
                Timestamp.from(now));
    }

    /** A due advice, with what the issuer needs to apply it. */
    public record DueAdvice(
            UUID id,
            UUID authorizationId,
            String issuerCode,
            String acquirerCode,
            int attempts,
            byte[] panCiphertext,
            int expMonth,
            int expYear,
            String stan,
            String rrn,
            String entryMode,
            String merchantName,
            String mcc,
            String merchantCity,
            String merchantCountry,
            long amountMinor,
            String currency,
            String authorizationCode,
            boolean tokenized,
            Instant approvedAt) {}

    /** Claims due advices with a lease, as the reversal outbox does (ADR 0023). */
    List<DueAdvice> claimDue(Instant now, Instant leaseUntil, int limit) {
        return jdbc.query(
                """
                UPDATE issuer_advice_outbox o SET next_attempt_at = ?, attempts = o.attempts + 1
                FROM authorizations a JOIN members i ON i.id = a.issuer_id JOIN members acq ON acq.id = a.acquirer_id
                WHERE a.id = o.authorization_id AND o.id IN (
                    SELECT id FROM issuer_advice_outbox
                    WHERE status = 'PENDING' AND next_attempt_at <= ?
                    ORDER BY next_attempt_at LIMIT ? FOR UPDATE SKIP LOCKED)
                RETURNING o.id, o.authorization_id, i.code AS issuer_code, acq.code AS acquirer_code, o.attempts,
                    o.pan_ciphertext, o.exp_month, o.exp_year, o.stan, o.rrn, o.entry_mode, a.merchant_name, a.mcc,
                    o.merchant_city, o.merchant_country, a.amount_minor, a.currency, a.authorization_code,
                    a.tokenized, a.answered_at
                """,
                (rs, rowNum) -> new DueAdvice(
                        rs.getObject("id", UUID.class),
                        rs.getObject("authorization_id", UUID.class),
                        rs.getString("issuer_code"),
                        rs.getString("acquirer_code"),
                        rs.getInt("attempts"),
                        rs.getBytes("pan_ciphertext"),
                        rs.getInt("exp_month"),
                        rs.getInt("exp_year"),
                        rs.getString("stan"),
                        rs.getString("rrn"),
                        rs.getString("entry_mode"),
                        rs.getString("merchant_name"),
                        rs.getString("mcc"),
                        rs.getString("merchant_city"),
                        rs.getString("merchant_country"),
                        rs.getLong("amount_minor"),
                        rs.getString("currency"),
                        rs.getString("authorization_code"),
                        rs.getBoolean("tokenized"),
                        rs.getTimestamp("answered_at").toInstant()),
                Timestamp.from(leaseUntil),
                Timestamp.from(now),
                limit);
    }

    /** Delivered: the card number is erased. Fenced by the claim's attempt number (C3 review). */
    void delivered(DueAdvice claim, Instant now) {
        jdbc.update("""
                UPDATE issuer_advice_outbox SET status = 'DELIVERED', delivered_at = ?, pan_ciphertext = NULL
                WHERE id = ? AND status = 'PENDING' AND attempts = ?
                """, Timestamp.from(now), claim.id(), claim.attempts());
    }

    void retryAt(DueAdvice claim, Instant at) {
        jdbc.update(
                "UPDATE issuer_advice_outbox SET next_attempt_at = ? WHERE id = ? AND status = 'PENDING' AND attempts = ?",
                Timestamp.from(at),
                claim.id(),
                claim.attempts());
    }
}
