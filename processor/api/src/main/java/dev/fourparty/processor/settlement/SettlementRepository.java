package dev.fourparty.processor.settlement;

import dev.fourparty.processor.payment.NetworkClient;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Settlement reports, their lines and payouts (V4; ADR 0031), in explicit SQL. */
@Repository
class SettlementRepository {

    private final JdbcTemplate jdbc;

    SettlementRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * One booking at a time: a report read twice at once is booked once, and two reports never read
     * and pay out the same merchant's balance at once (payouts are the balance, ADR 0033).
     */
    void lock(String reportId) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended('settlement-booking', 0))", rs -> {});
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", rs -> {}, "settlement-report:" + reportId);
    }

    /** Booked, or rejected for a human: either way the poller need not read it again. */
    boolean known(String reportId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM settlement_reports WHERE report_id = ?)
                    OR EXISTS (SELECT 1 FROM rejected_settlement_reports WHERE report_id = ?)
                """, Boolean.class, reportId, reportId));
    }

    void reject(String reportId, String reason, Instant now) {
        jdbc.update(
                "INSERT INTO rejected_settlement_reports (report_id, reason, rejected_at) VALUES (?, ?, ?)"
                        + " ON CONFLICT DO NOTHING",
                reportId,
                reason,
                Timestamp.from(now));
    }

    /** Locks the payments a report names, in id order, so two bookings can't deadlock. */
    void lockPayments(List<UUID> ids) {
        jdbc.queryForList(
                "SELECT id FROM payments WHERE id = ANY(?) ORDER BY id FOR NO KEY UPDATE", UUID.class, (Object)
                        ids.toArray(UUID[]::new));
    }

    /**
     * The network settled a record whose clearing answer we lost: the report is proof it was accepted,
     * under this clearing id (money review of PR5).
     */
    boolean acceptFromReport(UUID paymentId, String clearingId, Instant now) {
        return jdbc.update("""
                UPDATE payments SET clearing_status = 'ACCEPTED', clearing_id = ?, updated_at = ?
                WHERE id = ? AND clearing_status = 'SUBMITTED'
                """, clearingId, Timestamp.from(now), paymentId) == 1;
    }

    boolean exists(String reportId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM settlement_reports WHERE report_id = ?)", Boolean.class, reportId));
    }

    /** A payment a report line names, with what reconciling and paying it needs. Locked. */
    record PaymentForLine(
            UUID id,
            UUID merchantId,
            String status,
            Long capturedAmountMinor,
            String currency,
            String clearingStatus,
            String clearingId,
            int mscBps) {}

    Optional<PaymentForLine> payment(UUID paymentId) {
        return jdbc
                .query(
                        """
                        SELECT p.id, p.merchant_id, p.status, p.captured_amount_minor, p.currency,
                            p.clearing_status, p.clearing_id, m.msc_bps
                        FROM payments p JOIN merchants m ON m.id = p.merchant_id
                        WHERE p.id = ? FOR NO KEY UPDATE OF p
                        """,
                        (rs, n) -> new PaymentForLine(
                                rs.getObject("id", UUID.class),
                                rs.getObject("merchant_id", UUID.class),
                                rs.getString("status"),
                                rs.getObject("captured_amount_minor", Long.class),
                                rs.getString("currency"),
                                rs.getString("clearing_status"),
                                rs.getString("clearing_id"),
                                rs.getInt("msc_bps")),
                        paymentId)
                .stream()
                .findFirst();
    }

    /** A refund a report line names (ADR 0033), locked. */
    record RefundForLine(
            UUID id,
            UUID merchantId,
            UUID paymentId,
            String status,
            long amountMinor,
            String currency,
            String clearingStatus,
            String clearingId) {}

    Optional<RefundForLine> refund(UUID refundId) {
        return jdbc
                .query(
                        """
                        SELECT id, merchant_id, payment_id, status, amount_minor, currency, clearing_status, clearing_id
                        FROM refunds WHERE id = ? FOR NO KEY UPDATE
                        """,
                        (rs, n) -> new RefundForLine(
                                rs.getObject("id", UUID.class),
                                rs.getObject("merchant_id", UUID.class),
                                rs.getObject("payment_id", UUID.class),
                                rs.getString("status"),
                                rs.getLong("amount_minor"),
                                rs.getString("currency"),
                                rs.getString("clearing_status"),
                                rs.getString("clearing_id")),
                        refundId)
                .stream()
                .findFirst();
    }

    /** As {@link #acceptFromReport}, for a refund whose clearing answer we lost. */
    boolean acceptRefundFromReport(UUID refundId, String clearingId, Instant now) {
        return jdbc.update("""
                UPDATE refunds SET clearing_status = 'ACCEPTED', clearing_id = ?, updated_at = ?
                WHERE id = ? AND clearing_status = 'SUBMITTED'
                """, clearingId, Timestamp.from(now), refundId) == 1;
    }

    boolean markRefundSucceeded(UUID refundId, String reportId, Instant now) {
        return jdbc.update("""
                UPDATE refunds SET status = 'SUCCEEDED', settlement_report_id = ?, settled_at = ?, updated_at = ?
                WHERE id = ? AND status = 'PENDING' AND clearing_status = 'ACCEPTED'
                """, reportId, Timestamp.from(now), Timestamp.from(now), refundId) == 1;
    }

    /** Refunds are locked after payments, each in id order, so two bookings never deadlock. */
    /** A dispute a line settles a step of (PR7): its amount never changes, so it is read, not locked. */
    record DisputeForLine(UUID id, UUID merchantId, UUID paymentId, long amountMinor, String currency) {}

    Optional<DisputeForLine> dispute(String networkDisputeId) {
        return jdbc
                .query(
                        "SELECT id, merchant_id, payment_id, amount_minor, currency FROM disputes WHERE network_dispute_id = ?",
                        (rs, n) -> new DisputeForLine(
                                rs.getObject("id", UUID.class),
                                rs.getObject("merchant_id", UUID.class),
                                rs.getObject("payment_id", UUID.class),
                                rs.getLong("amount_minor"),
                                rs.getString("currency")),
                        networkDisputeId)
                .stream()
                .findFirst();
    }

    /** Whether this step of the dispute was paid by an earlier line (the unique index backs it). */
    boolean disputeStepSettled(UUID disputeId, String type) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM settlement_lines WHERE dispute_id = ? AND type = ?)",
                Boolean.class,
                disputeId,
                type));
    }

    /** Whether the payment's sale was paid to its merchant by an earlier line. */
    boolean salePaid(UUID paymentId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM settlement_lines WHERE payment_id = ? AND type = 'SALE')",
                Boolean.class,
                paymentId));
    }

    void lockRefunds(List<UUID> ids) {
        for (UUID id : ids) {
            jdbc.query("SELECT 1 FROM refunds WHERE id = ? FOR NO KEY UPDATE", rs -> {}, id);
        }
    }

    boolean settledInAnotherReport(String clearingId, String reportId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM settlement_lines WHERE clearing_id = ? AND report_id <> ?)",
                Boolean.class,
                clearingId,
                reportId));
    }

    void insertReport(
            NetworkClient.SettlementReport r,
            String reconciliation,
            String differences,
            UUID transactionId,
            Instant now) {
        jdbc.update(
                """
                INSERT INTO settlement_reports (report_id, cycle_id, business_date, currency, record_count,
                    gross_minor, interchange_minor, scheme_fee_minor, net_minor, direction, reconciliation,
                    differences, transaction_id, received_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?)
                """,
                r.reportId(),
                r.cycleId(),
                Date.valueOf(r.businessDate()),
                r.currency(),
                r.recordCount(),
                r.grossMinor(),
                r.interchangeMinor(),
                r.schemeFeeMinor(),
                r.netMinor(),
                r.direction(),
                reconciliation,
                differences,
                transactionId,
                Timestamp.from(now));
    }

    UUID insertPayout(
            UUID merchantId,
            String reportId,
            long amountMinor,
            String currency,
            int paymentCount,
            long carriedMinor,
            UUID txn,
            Instant now) {
        return jdbc.queryForObject(
                """
                INSERT INTO payouts (merchant_id, report_id, amount_minor, currency, payment_count, carried_minor,
                    status, transaction_id, created_at, paid_at)
                VALUES (?, ?, ?, ?, ?, ?, 'PAID', ?, ?, ?) RETURNING id
                """,
                UUID.class,
                merchantId,
                reportId,
                amountMinor,
                currency,
                paymentCount,
                carriedMinor,
                txn,
                Timestamp.from(now),
                Timestamp.from(now));
    }

    void insertLine(
            String reportId,
            int lineNo,
            NetworkClient.SettlementLine line,
            UUID paymentId,
            UUID refundId,
            UUID disputeId,
            UUID payoutId,
            long mscMinor) {
        jdbc.update(
                """
                INSERT INTO settlement_lines (report_id, line_no, clearing_id, record_id, payment_id, refund_id,
                    dispute_id, type, payout_id, amount_minor, interchange_minor, scheme_fee_minor, msc_minor)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                reportId,
                lineNo,
                line.clearingId(),
                line.recordId(),
                paymentId,
                refundId,
                disputeId,
                line.type(),
                payoutId,
                line.amountMinor(),
                line.interchangeMinor(),
                line.schemeFeeMinor(),
                mscMinor);
    }

    boolean markSettled(UUID paymentId, String reportId, Instant now) {
        int updated = jdbc.update("""
                UPDATE payments SET status = 'SETTLED', settlement_report_id = ?, settled_at = ?, updated_at = ?
                WHERE id = ? AND status = 'CAPTURED' AND clearing_status = 'ACCEPTED'
                """, reportId, Timestamp.from(now), Timestamp.from(now), paymentId);
        if (updated == 1) {
            jdbc.update(
                    "INSERT INTO payment_events (payment_id, from_status, to_status, detail, created_at)"
                            + " VALUES (?, 'CAPTURED', 'SETTLED', ?, ?)",
                    paymentId,
                    "settled in " + reportId,
                    Timestamp.from(now));
        }
        return updated == 1;
    }

    // --- Payouts, for the merchant API.

    record PayoutRow(
            UUID id,
            String reportId,
            java.time.LocalDate businessDate,
            long amountMinor,
            String currency,
            int paymentCount,
            String status,
            Instant createdAt,
            Instant paidAt,
            long carriedMinor,
            UUID merchantId) {}

    private static final String PAYOUT_SELECT = """
            SELECT po.id, po.report_id, r.business_date, po.amount_minor, po.currency, po.payment_count, po.status,
                po.created_at, po.paid_at, po.carried_minor, po.merchant_id
            FROM payouts po JOIN settlement_reports r ON r.report_id = po.report_id
            """;

    private static PayoutRow payout(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new PayoutRow(
                rs.getObject("id", UUID.class),
                rs.getString("report_id"),
                rs.getDate("business_date").toLocalDate(),
                rs.getLong("amount_minor"),
                rs.getString("currency"),
                rs.getInt("payment_count"),
                rs.getString("status"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("paid_at").toInstant(),
                rs.getLong("carried_minor"),
                rs.getObject("merchant_id", UUID.class));
    }

    List<PayoutRow> payouts(UUID merchantId, int limit) {
        return jdbc.query(
                PAYOUT_SELECT + " WHERE po.merchant_id = ? ORDER BY po.created_at DESC, po.id DESC LIMIT ?",
                SettlementRepository::payout,
                merchantId,
                limit);
    }

    Optional<PayoutRow> payout(UUID merchantId, UUID id) {
        return jdbc
                .query(
                        PAYOUT_SELECT + " WHERE po.merchant_id = ? AND po.id = ?",
                        SettlementRepository::payout,
                        merchantId,
                        id)
                .stream()
                .findFirst();
    }

    /** A payout's line: a payment, or a refund (its payment, the refund, a negative amount). */
    record PayoutLine(UUID paymentId, UUID refundId, UUID disputeId, String type, long amountMinor, long mscMinor) {}

    List<PayoutLine> payoutLines(UUID payoutId) {
        return jdbc.query(
                """
                SELECT coalesce(l.payment_id, r.payment_id, d.payment_id) AS payment_id, l.refund_id, l.dispute_id,
                    l.type, l.amount_minor, l.msc_minor
                FROM settlement_lines l LEFT JOIN refunds r ON r.id = l.refund_id
                    LEFT JOIN disputes d ON d.id = l.dispute_id
                WHERE l.payout_id = ? ORDER BY l.line_no
                """,
                (rs, n) -> new PayoutLine(
                        rs.getObject("payment_id", UUID.class),
                        rs.getObject("refund_id", UUID.class),
                        rs.getObject("dispute_id", UUID.class),
                        rs.getString("type"),
                        rs.getLong("amount_minor"),
                        rs.getLong("msc_minor")),
                payoutId);
    }

    Optional<PayoutRow> payoutById(UUID id) {
        return jdbc.query(PAYOUT_SELECT + " WHERE po.id = ?", SettlementRepository::payout, id).stream()
                .findFirst();
    }
}
