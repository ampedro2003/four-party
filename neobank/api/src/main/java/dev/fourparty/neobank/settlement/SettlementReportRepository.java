package dev.fourparty.neobank.settlement;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Settlement reports from the network and what we cleared (V10; N5). JdbcTemplate, as for all money code. */
@Repository
public class SettlementReportRepository {

    private final JdbcTemplate jdbc;

    public SettlementReportRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** One report at a time per id, so a report delivered twice at once is booked once. */
    void lock(String reportId) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", rs -> {}, "settlement-report:" + reportId);
    }

    boolean exists(String reportId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM settlement_reports WHERE report_id = ?)", Boolean.class, reportId));
    }

    /** What we recorded for a clearing id: its amount and outcome, if we received it. */
    record OurClearing(long amountMinor, String currency, String outcome, boolean refund) {}

    Optional<OurClearing> clearing(String clearingId) {
        return jdbc
                .query(
                        "SELECT amount_minor, currency, outcome, type FROM card_clearings WHERE clearing_id = ?",
                        (rs, n) -> new OurClearing(
                                rs.getLong(1), rs.getString(2), rs.getString(3), "REFUND".equals(rs.getString(4))),
                        clearingId)
                .stream()
                .findFirst();
    }

    /** The posting we made for a dispute step (N6), by the network's dispute id. */
    record OurDisputePosting(long amountMinor, String currency) {}

    Optional<OurDisputePosting> disputePosting(String networkDisputeId, String type) {
        return jdbc
                .query("""
                        SELECT p.amount_minor, p.currency FROM card_dispute_postings p
                        JOIN card_disputes d ON d.id = p.dispute_id
                        WHERE d.network_dispute_id = ? AND p.type = ?
                        """, (rs, n) -> new OurDisputePosting(rs.getLong(1), rs.getString(2)), networkDisputeId, type)
                .stream()
                .findFirst();
    }

    /** Whether another report already settled this clearing (the network settling it twice). */
    boolean disputeStepSettledInAnotherReport(String disputeId, String type, String reportId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM settlement_report_lines WHERE dispute_id = ? AND type = ? AND report_id <> ?)",
                Boolean.class,
                disputeId,
                type,
                reportId));
    }

    boolean settledInAnotherReport(String clearingId, String reportId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM settlement_report_lines WHERE clearing_id = ? AND report_id <> ?)",
                Boolean.class,
                clearingId,
                reportId));
    }

    void insert(
            SettlementReportService.Report r,
            UUID transactionId,
            String reconciliation,
            String differences,
            Instant now) {
        jdbc.update(
                """
                INSERT INTO settlement_reports (report_id, cycle_id, business_date, currency, record_count, gross_minor,
                    interchange_minor, scheme_fee_minor, net_minor, direction, transaction_id, reconciliation,
                    differences, received_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?)
                """,
                r.reportId(),
                r.cycleId(),
                Date.valueOf(LocalDate.parse(r.businessDate())),
                r.currency(),
                r.recordCount(),
                r.grossMinor(),
                r.interchangeMinor(),
                r.schemeFeeMinor(),
                r.netMinor(),
                r.direction(),
                transactionId,
                reconciliation,
                differences,
                Timestamp.from(now));
        // A repeated line is a reconciliation difference (DUPLICATE_LINE), stored once (N5 review).
        for (SettlementReportService.Line line : r.lines()) {
            jdbc.update(
                    """
                    INSERT INTO settlement_report_lines (report_id, clearing_id, amount_minor, interchange_minor,
                        scheme_fee_minor, type, dispute_id)
                    VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
                    """,
                    r.reportId(),
                    line.clearingId(),
                    line.amountMinor(),
                    line.interchangeMinor(),
                    line.schemeFeeMinor(),
                    line.type(),
                    line.disputeId());
        }
    }
}
