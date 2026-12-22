package dev.fourparty.processor.payment;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Payments, their events, action keys and the reversal outbox, in explicit SQL (PR2 design). */
@Repository
class PaymentRepository {

    private static final String COLUMNS = """
            id, merchant_id, reference, amount_minor, currency, entry_mode, card_bin, card_last4, exp_month,
            exp_year, status, response_code, authorization_code, decline_reason, created_at, updated_at,
            captured_amount_minor, clearing_status, clearing_id, clearing_rejection, settled_at,
            refunded_amount_minor AS refunded_minor, disputed_amount_minor AS disputed_minor, authentication
            """;

    /**
     * Reserves a refund's amount on the payment, or nothing if that would refund more than was captured.
     * One atomic UPDATE, re-checked against the row's latest version, so concurrent refunds can't
     * together exceed the capture (money review of PR6); the CHECK in V6 backs it.
     */
    boolean reserveRefund(UUID paymentId, long amountMinor) {
        return jdbc.update("""
                UPDATE payments SET refunded_amount_minor = refunded_amount_minor + ?
                WHERE id = ? AND refunded_amount_minor + disputed_amount_minor + ? <= captured_amount_minor
                """, amountMinor, paymentId, amountMinor) == 1;
    }

    private final JdbcTemplate jdbc;

    PaymentRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Serializes requests with the same merchant and Idempotency-Key until the transaction ends. */
    void lockKey(UUID merchantId, String idempotencyKey) {
        jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", merchantId + "|" + idempotencyKey);
    }

    record Keyed(Payment payment, String fingerprint) {}

    Optional<Keyed> findByKey(UUID merchantId, String idempotencyKey) {
        return jdbc
                .query(
                        "SELECT " + COLUMNS
                                + ", request_fingerprint FROM payments WHERE merchant_id = ? AND idempotency_key = ?",
                        (rs, n) -> new Keyed(payment(rs, n), rs.getString("request_fingerprint")),
                        merchantId,
                        idempotencyKey)
                .stream()
                .findFirst();
    }

    UUID insertReceived(UUID merchantId, String idempotencyKey, String fingerprint, PaymentRequest r, Instant now) {
        // The payment and its first event in one statement: one round trip instead of two (PL6b).
        return jdbc.queryForObject(
                """
                WITH received AS (
                    INSERT INTO payments (merchant_id, idempotency_key, request_fingerprint, reference, amount_minor,
                        currency, entry_mode, card_bin, card_last4, exp_month, exp_year, status, created_at,
                        updated_at, authentication)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'RECEIVED', ?, ?, ?)
                    RETURNING id
                ), logged AS (
                    INSERT INTO payment_events (payment_id, from_status, to_status, detail, created_at)
                    SELECT id, NULL, 'RECEIVED', NULL, ? FROM received
                )
                SELECT id FROM received
                """,
                UUID.class,
                merchantId,
                idempotencyKey,
                fingerprint,
                r.reference(),
                r.amountMinor(),
                r.currency(),
                r.entryMode(),
                r.cardNumber().substring(0, 6),
                r.cardNumber().substring(r.cardNumber().length() - 4),
                r.expMonth(),
                r.expYear(),
                Timestamp.from(now),
                Timestamp.from(now),
                r.authentication(),
                Timestamp.from(now));
    }

    /**
     * One guarded state change with its event (ADR 0025). Returns false if the payment was not in
     * {@code from} any more: someone else moved it first.
     */
    boolean transition(
            UUID id,
            String from,
            String to,
            String responseCode,
            String authorizationCode,
            String declineReason,
            String detail,
            Instant now) {
        // The change and its event in one statement (PL6b); the event is written only if the row moved.
        Integer moved = jdbc.queryForObject(
                """
                WITH moved AS (
                    UPDATE payments SET status = ?, updated_at = ?,
                        response_code = coalesce(?, response_code),
                        authorization_code = coalesce(?, authorization_code),
                        decline_reason = coalesce(?, decline_reason)
                    WHERE id = ? AND status = ?
                    RETURNING id
                ), logged AS (
                    INSERT INTO payment_events (payment_id, from_status, to_status, detail, created_at)
                    SELECT id, ?, ?, ?, ? FROM moved
                )
                SELECT count(*) FROM moved
                """,
                Integer.class,
                to,
                Timestamp.from(now),
                responseCode,
                authorizationCode,
                declineReason,
                id,
                from,
                from,
                to,
                detail,
                Timestamp.from(now));
        return moved != null && moved == 1;
    }

    /** {@code AUTHORIZED → CAPTURED} for an amount up to the authorized one (ADR 0031), with its event. */
    boolean capture(UUID id, long amountMinor, Instant now) {
        Integer moved = jdbc.queryForObject(
                """
                WITH moved AS (
                    UPDATE payments SET status = 'CAPTURED', captured_amount_minor = ?, updated_at = ?
                    WHERE id = ? AND status = 'AUTHORIZED' AND ? BETWEEN 1 AND amount_minor
                    RETURNING id
                ), logged AS (
                    INSERT INTO payment_events (payment_id, from_status, to_status, detail, created_at)
                    SELECT id, 'AUTHORIZED', 'CAPTURED', ?, ? FROM moved
                )
                SELECT count(*) FROM moved
                """,
                Integer.class,
                amountMinor,
                Timestamp.from(now),
                id,
                amountMinor,
                "capture " + amountMinor,
                Timestamp.from(now));
        return moved != null && moved == 1;
    }

    Optional<Payment> find(UUID merchantId, UUID id) {
        return jdbc
                .query(
                        "SELECT " + COLUMNS + " FROM payments WHERE id = ? AND merchant_id = ?",
                        PaymentRepository::payment,
                        id,
                        merchantId)
                .stream()
                .findFirst();
    }

    Optional<Payment> lock(UUID merchantId, UUID id) {
        return jdbc
                .query(
                        "SELECT " + COLUMNS + " FROM payments WHERE id = ? AND merchant_id = ? FOR NO KEY UPDATE",
                        PaymentRepository::payment,
                        id,
                        merchantId)
                .stream()
                .findFirst();
    }

    List<Payment> latest(UUID merchantId, int limit) {
        return jdbc.query(
                "SELECT " + COLUMNS + " FROM payments WHERE merchant_id = ? ORDER BY created_at DESC, id DESC LIMIT ?",
                PaymentRepository::payment,
                merchantId,
                limit);
    }

    List<String> events(UUID paymentId) {
        return jdbc.queryForList(
                "SELECT to_status FROM payment_events WHERE payment_id = ? ORDER BY created_at, id",
                String.class,
                paymentId);
    }

    // --- Capture and cancel idempotency.

    record Action(UUID paymentId, String action, Long amountMinor, String currency) {}

    Optional<Action> findAction(UUID merchantId, String idempotencyKey) {
        return jdbc
                .query(
                        "SELECT payment_id, action, amount_minor, currency FROM payment_actions"
                                + " WHERE merchant_id = ? AND idempotency_key = ?",
                        (rs, n) -> new Action(
                                rs.getObject("payment_id", UUID.class),
                                rs.getString("action"),
                                rs.getObject("amount_minor", Long.class),
                                rs.getString("currency")),
                        merchantId,
                        idempotencyKey)
                .stream()
                .findFirst();
    }

    void insertAction(
            UUID merchantId,
            String idempotencyKey,
            UUID paymentId,
            String action,
            Long amountMinor,
            String currency,
            Instant now) {
        jdbc.update(
                "INSERT INTO payment_actions (merchant_id, idempotency_key, payment_id, action, amount_minor, currency,"
                        + " created_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                merchantId,
                idempotencyKey,
                paymentId,
                action,
                amountMinor,
                currency,
                Timestamp.from(now));
    }

    // --- Stale RECEIVED payments and the reversal outbox.

    /**
     * RECEIVED payments older than the cutoff, locked (SKIP LOCKED only skips rows another transaction
     * holds; a payment mid-call holds no lock). A late conclusion is safe because every transition is
     * guarded: whichever moves the payment out of RECEIVED first wins.
     */
    List<UUID> lockStaleReceived(Instant cutoff, int limit) {
        return jdbc.queryForList("""
                SELECT id FROM payments WHERE status = 'RECEIVED' AND created_at < ?
                ORDER BY created_at LIMIT ? FOR UPDATE SKIP LOCKED
                """, UUID.class, Timestamp.from(cutoff), limit);
    }

    void enqueueReversal(UUID paymentId, String reason, Instant now) {
        jdbc.update("""
                INSERT INTO network_reversal_outbox (payment_id, reason, next_attempt_at, created_at)
                VALUES (?, ?, ?, ?) ON CONFLICT (payment_id) DO NOTHING
                """, paymentId, reason, Timestamp.from(now), Timestamp.from(now));
    }

    record DueReversal(UUID id, UUID paymentId, String reason, int attempts) {}

    /** Claims due reversals with a lease, committed before anything is sent (ADR 0014's pattern). */
    List<DueReversal> claimDue(Instant now, Instant leaseUntil, int limit) {
        return jdbc.query(
                """
                UPDATE network_reversal_outbox SET next_attempt_at = ?, attempts = attempts + 1
                WHERE id IN (
                    SELECT id FROM network_reversal_outbox
                    WHERE status = 'PENDING' AND next_attempt_at <= ?
                    ORDER BY next_attempt_at LIMIT ? FOR UPDATE SKIP LOCKED)
                RETURNING id, payment_id, reason, attempts
                """,
                (rs, n) -> new DueReversal(
                        rs.getObject("id", UUID.class),
                        rs.getObject("payment_id", UUID.class),
                        rs.getString("reason"),
                        rs.getInt("attempts")),
                Timestamp.from(leaseUntil),
                Timestamp.from(now),
                limit);
    }

    void delivered(UUID id, Instant now) {
        jdbc.update(
                "UPDATE network_reversal_outbox SET status = 'DELIVERED', delivered_at = ? WHERE id = ? AND status = 'PENDING'",
                Timestamp.from(now),
                id);
    }

    void retryAt(UUID id, Instant at) {
        jdbc.update(
                "UPDATE network_reversal_outbox SET next_attempt_at = ? WHERE id = ? AND status = 'PENDING'",
                Timestamp.from(at),
                id);
    }

    private static Payment payment(ResultSet rs, int rowNum) throws SQLException {
        return new Payment(
                rs.getObject("id", UUID.class),
                rs.getObject("merchant_id", UUID.class),
                rs.getString("reference"),
                rs.getLong("amount_minor"),
                rs.getString("currency"),
                rs.getString("entry_mode"),
                rs.getString("card_bin"),
                rs.getString("card_last4"),
                rs.getInt("exp_month"),
                rs.getInt("exp_year"),
                rs.getString("status"),
                rs.getString("response_code"),
                rs.getString("authorization_code"),
                rs.getString("decline_reason"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant(),
                rs.getObject("captured_amount_minor", Long.class),
                rs.getString("clearing_status"),
                rs.getString("clearing_id"),
                rs.getString("clearing_rejection"),
                rs.getTimestamp("settled_at") == null
                        ? null
                        : rs.getTimestamp("settled_at").toInstant(),
                rs.getLong("refunded_minor"),
                rs.getLong("disputed_minor"),
                rs.getString("authentication"));
    }

    /**
     * Whether a capture, cancel or refund already used this key: refunds share the payment operations' key
     * space. One round trip for both checks.
     */
    boolean keyUsedByActionOrRefund(UUID merchantId, String idempotencyKey) {
        return Boolean.TRUE.equals(
                jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM payment_actions WHERE merchant_id = ? AND idempotency_key = ?)
                    OR EXISTS (SELECT 1 FROM refunds WHERE merchant_id = ? AND idempotency_key = ?)
                """, Boolean.class, merchantId, idempotencyKey, merchantId, idempotencyKey));
    }

    /** Whether a payment or a refund already used this key: one round trip for both checks. */
    boolean keyUsedByPaymentOrRefund(UUID merchantId, String idempotencyKey) {
        return Boolean.TRUE.equals(
                jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM payments WHERE merchant_id = ? AND idempotency_key = ?)
                    OR EXISTS (SELECT 1 FROM refunds WHERE merchant_id = ? AND idempotency_key = ?)
                """, Boolean.class, merchantId, idempotencyKey, merchantId, idempotencyKey));
    }
}
