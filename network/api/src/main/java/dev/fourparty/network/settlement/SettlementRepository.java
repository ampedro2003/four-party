package dev.fourparty.network.settlement;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Settlement cycles, positions and the issuer report outbox (V4; ADR 0029). */
@Repository
public class SettlementRepository {

    private final JdbcTemplate jdbc;

    public SettlementRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** One close at a time, so two closes never take the same records. */
    void lockClose() {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended('settlement-close', 0))", rs -> {});
    }

    Optional<UUID> findCycleByKey(String idempotencyKey) {
        return jdbc
                .queryForList("SELECT id FROM settlement_cycles WHERE idempotency_key = ?", UUID.class, idempotencyKey)
                .stream()
                .findFirst();
    }

    UUID insertCycle(String idempotencyKey, LocalDate businessDate, SettlementProperties rates, Instant now) {
        return jdbc.queryForObject(
                """
                INSERT INTO settlement_cycles (idempotency_key, business_date, interchange_bps, acquirer_fee_bps,
                    issuer_fee_bps, record_count, closed_at)
                VALUES (?, ?, ?, ?, ?, 0, ?) RETURNING id
                """,
                UUID.class,
                idempotencyKey,
                Date.valueOf(businessDate),
                rates.interchangeBps(),
                rates.acquirerFeeBps(),
                rates.issuerFeeBps(),
                Timestamp.from(now));
    }

    /**
     * Takes every accepted, unsettled record into the cycle and fixes its fees: basis points of the
     * amount, rounded half up to a minor unit (amounts are positive, so integer division of
     * {@code amount × bps + 5000} by 10 000 is half up). Dispute records carry no interchange and no
     * fees (ADR 0036).
     */
    int assignRecords(UUID cycleId, SettlementProperties rates) {
        int count = jdbc.update("""
                UPDATE clearing_records SET cycle_id = ?,
                    interchange_minor = CASE WHEN dispute_id IS NULL THEN (amount_minor * ? + 5000) / 10000 ELSE 0 END,
                    acquirer_fee_minor = CASE WHEN dispute_id IS NULL THEN (amount_minor * ? + 5000) / 10000 ELSE 0 END,
                    issuer_fee_minor = CASE WHEN dispute_id IS NULL THEN (amount_minor * ? + 5000) / 10000 ELSE 0 END
                WHERE cycle_id IS NULL
                """, cycleId, rates.interchangeBps(), rates.acquirerFeeBps(), rates.issuerFeeBps());
        jdbc.update("UPDATE settlement_cycles SET record_count = ? WHERE id = ?", count, cycleId);
        return count;
    }

    /**
     * A record's amount and interchange as they settle: a refund, a chargeback and an arbitration ruled
     * for the issuer flow back to the issuer, so they are negative; scheme fees stay positive (ADRs 0033,
     * 0036). Records keep the magnitudes.
     */
    private static final String BACK = "type IN ('REFUND', 'CHARGEBACK', 'ARBITRATION')";

    private static final String SIGNED_AMOUNT = "CASE WHEN " + BACK + " THEN -amount_minor ELSE amount_minor END";

    private static final String SIGNED_INTERCHANGE =
            "CASE WHEN " + BACK + " THEN -interchange_minor ELSE interchange_minor END";

    /** Net positions per member and currency, from the cycle's records (ADRs 0029, 0033). */
    void insertPositions(UUID cycleId) {
        jdbc.update("""
                INSERT INTO settlement_positions (cycle_id, member_id, role, currency, record_count, gross_minor,
                    interchange_minor, scheme_fee_minor, net_minor)
                SELECT cycle_id, issuer_id, 'ISSUER', currency, count(*), sum(%1$s), sum(%2$s),
                    sum(issuer_fee_minor), -(sum(%1$s) - sum(%2$s) + sum(issuer_fee_minor))
                FROM clearing_records WHERE cycle_id = ? GROUP BY cycle_id, issuer_id, currency
                """.formatted(SIGNED_AMOUNT, SIGNED_INTERCHANGE), cycleId);
        jdbc.update("""
                INSERT INTO settlement_positions (cycle_id, member_id, role, currency, record_count, gross_minor,
                    interchange_minor, scheme_fee_minor, net_minor)
                SELECT cycle_id, acquirer_id, 'ACQUIRER', currency, count(*), sum(%1$s), sum(%2$s),
                    sum(acquirer_fee_minor), sum(%1$s) - sum(%2$s) - sum(acquirer_fee_minor)
                FROM clearing_records WHERE cycle_id = ? GROUP BY cycle_id, acquirer_id, currency
                """.formatted(SIGNED_AMOUNT, SIGNED_INTERCHANGE), cycleId);
    }

    void enqueueIssuerReports(UUID cycleId, Instant now) {
        jdbc.update("""
                INSERT INTO issuer_settlement_outbox (position_id, next_attempt_at, created_at)
                SELECT id, ?, ? FROM settlement_positions WHERE cycle_id = ? AND role = 'ISSUER'
                """, Timestamp.from(now), Timestamp.from(now), cycleId);
    }

    record Cycle(
            UUID id,
            LocalDate businessDate,
            int interchangeBps,
            int acquirerFeeBps,
            int issuerFeeBps,
            int recordCount,
            Instant closedAt) {}

    private static final String CYCLE_COLUMNS =
            "id, business_date, interchange_bps, acquirer_fee_bps, issuer_fee_bps, record_count, closed_at";

    private static Cycle cycle(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Cycle(
                rs.getObject("id", UUID.class),
                rs.getDate("business_date").toLocalDate(),
                rs.getInt("interchange_bps"),
                rs.getInt("acquirer_fee_bps"),
                rs.getInt("issuer_fee_bps"),
                rs.getInt("record_count"),
                rs.getTimestamp("closed_at").toInstant());
    }

    Optional<Cycle> findCycle(UUID id) {
        return jdbc
                .query("SELECT " + CYCLE_COLUMNS + " FROM settlement_cycles WHERE id = ?", (rs, n) -> cycle(rs), id)
                .stream()
                .findFirst();
    }

    /** Newest first, after the cursor (an older id) if given. */
    List<Cycle> cycles(UUID before, int limit) {
        return before == null
                ? jdbc.query(
                        "SELECT " + CYCLE_COLUMNS + " FROM settlement_cycles ORDER BY id DESC LIMIT ?",
                        (rs, n) -> cycle(rs),
                        limit)
                : jdbc.query(
                        "SELECT " + CYCLE_COLUMNS + " FROM settlement_cycles WHERE id < ? ORDER BY id DESC LIMIT ?",
                        (rs, n) -> cycle(rs),
                        before,
                        limit);
    }

    record Position(
            UUID id,
            UUID cycleId,
            UUID memberId,
            String memberCode,
            String role,
            String currency,
            int recordCount,
            long grossMinor,
            long interchangeMinor,
            long schemeFeeMinor,
            long netMinor) {}

    private static final String POSITION_SELECT = """
            SELECT p.id, p.cycle_id, p.member_id, m.code, p.role, p.currency, p.record_count, p.gross_minor,
                p.interchange_minor, p.scheme_fee_minor, p.net_minor
            FROM settlement_positions p JOIN members m ON m.id = p.member_id
            """;

    private static Position position(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Position(
                rs.getObject("id", UUID.class),
                rs.getObject("cycle_id", UUID.class),
                rs.getObject("member_id", UUID.class),
                rs.getString("code"),
                rs.getString("role"),
                rs.getString("currency"),
                rs.getInt("record_count"),
                rs.getLong("gross_minor"),
                rs.getLong("interchange_minor"),
                rs.getLong("scheme_fee_minor"),
                rs.getLong("net_minor"));
    }

    List<Position> positions(UUID cycleId) {
        return jdbc.query(
                POSITION_SELECT + " WHERE p.cycle_id = ? ORDER BY p.role DESC, m.code, p.currency",
                (rs, n) -> position(rs),
                cycleId);
    }

    Optional<Position> findPosition(UUID id) {
        return jdbc.query(POSITION_SELECT + " WHERE p.id = ?", (rs, n) -> position(rs), id).stream()
                .findFirst();
    }

    /** One acquirer's reports, newest first, after the cursor if given. */
    List<Position> acquirerPositions(UUID acquirerId, UUID before, int limit) {
        return before == null
                ? jdbc.query(
                        POSITION_SELECT + " WHERE p.member_id = ? AND p.role = 'ACQUIRER' ORDER BY p.id DESC LIMIT ?",
                        (rs, n) -> position(rs),
                        acquirerId,
                        limit)
                : jdbc.query(
                        POSITION_SELECT
                                + " WHERE p.member_id = ? AND p.role = 'ACQUIRER' AND p.id < ? ORDER BY p.id DESC LIMIT ?",
                        (rs, n) -> position(rs),
                        acquirerId,
                        before,
                        limit);
    }

    record Line(
            UUID clearingId,
            String acquirerRecordId,
            String acquirerMessageId,
            UUID authorizationId,
            long amountMinor,
            String currency,
            long interchangeMinor,
            long schemeFeeMinor,
            String type,
            UUID disputeId) {}

    /** The records behind a position, with the fee its member pays; amounts signed as they settle. */
    List<Line> lines(Position position) {
        String fee = position.role().equals("ISSUER") ? "c.issuer_fee_minor" : "c.acquirer_fee_minor";
        String member = position.role().equals("ISSUER") ? "c.issuer_id" : "c.acquirer_id";
        return jdbc.query(
                """
                SELECT c.id, c.acquirer_record_id, a.acquirer_message_id, c.authorization_id,
                    CASE WHEN c.type IN ('REFUND', 'CHARGEBACK', 'ARBITRATION') THEN -c.amount_minor
                        ELSE c.amount_minor END AS amount_minor,
                    c.currency,
                    CASE WHEN c.type IN ('REFUND', 'CHARGEBACK', 'ARBITRATION') THEN -c.interchange_minor
                        ELSE c.interchange_minor END AS interchange_minor,
                    %s AS fee, c.type, c.dispute_id
                FROM clearing_records c JOIN authorizations a ON a.id = c.authorization_id
                WHERE c.cycle_id = ? AND %s = ? AND c.currency = ?
                ORDER BY c.id
                """.formatted(fee, member),
                (rs, n) -> new Line(
                        rs.getObject("id", UUID.class),
                        rs.getString("acquirer_record_id"),
                        rs.getString("acquirer_message_id"),
                        rs.getObject("authorization_id", UUID.class),
                        rs.getLong("amount_minor"),
                        rs.getString("currency"),
                        rs.getLong("interchange_minor"),
                        rs.getLong("fee"),
                        rs.getString("type"),
                        rs.getObject("dispute_id", UUID.class)),
                position.cycleId(),
                position.memberId(),
                position.currency());
    }

    record DueReport(UUID id, UUID positionId, String issuerCode, int attempts) {}

    /**
     * Claims due issuer reports with a lease, skipping any issuer whose clearing for that cycle is still
     * undelivered, or whose dispute updates behind that cycle's records are (ADR 0036): an issuer never
     * gets a report naming records it hasn't heard of.
     */
    List<DueReport> claimDue(Instant now, Instant leaseUntil, int limit) {
        return jdbc.query(
                """
                UPDATE issuer_settlement_outbox o SET next_attempt_at = ?, attempts = o.attempts + 1
                FROM settlement_positions p JOIN members m ON m.id = p.member_id
                WHERE p.id = o.position_id AND o.id IN (
                    SELECT x.id FROM issuer_settlement_outbox x JOIN settlement_positions xp ON xp.id = x.position_id
                    WHERE x.status = 'PENDING' AND x.next_attempt_at <= ?
                      AND NOT EXISTS (
                        SELECT 1 FROM clearing_records c JOIN issuer_clearing_batches b ON b.id = c.issuer_batch_id
                        WHERE c.cycle_id = xp.cycle_id AND c.issuer_id = xp.member_id AND b.status <> 'DELIVERED')
                      AND NOT EXISTS (
                        SELECT 1 FROM clearing_records c JOIN dispute_notifications d ON d.dispute_id = c.dispute_id
                        WHERE c.cycle_id = xp.cycle_id AND c.issuer_id = xp.member_id AND d.status <> 'DELIVERED')
                    ORDER BY x.next_attempt_at LIMIT ? FOR UPDATE OF x SKIP LOCKED)
                RETURNING o.id, o.position_id, m.code, o.attempts
                """,
                (rs, n) -> new DueReport(
                        rs.getObject("id", UUID.class),
                        rs.getObject("position_id", UUID.class),
                        rs.getString("code"),
                        rs.getInt("attempts")),
                Timestamp.from(leaseUntil),
                Timestamp.from(now),
                limit);
    }

    /** Fenced by the claim's attempt number, as in the other outboxes (C3 review). */
    void delivered(DueReport claim, Instant now) {
        jdbc.update(
                "UPDATE issuer_settlement_outbox SET status = 'DELIVERED', delivered_at = ? WHERE id = ? AND status = 'PENDING' AND attempts = ?",
                Timestamp.from(now),
                claim.id(),
                claim.attempts());
    }

    void retryAt(DueReport claim, Instant at) {
        jdbc.update(
                "UPDATE issuer_settlement_outbox SET next_attempt_at = ? WHERE id = ? AND status = 'PENDING' AND attempts = ?",
                Timestamp.from(at),
                claim.id(),
                claim.attempts());
    }
}
