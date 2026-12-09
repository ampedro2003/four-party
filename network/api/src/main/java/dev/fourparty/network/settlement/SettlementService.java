package dev.fourparty.network.settlement;

import dev.fourparty.network.error.ApiException;
import dev.fourparty.network.error.ErrorCode;
import dev.fourparty.network.registry.Member;
import dev.fourparty.network.routing.RoutingService;
import dev.fourparty.network.web.ApiTime;
import dev.fourparty.network.web.PublicId;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Settlement (C4 design; ADR 0029): closes cycles of accepted clearing records into net positions per
 * member and currency, with fees fixed per record, and builds the members' settlement reports.
 */
@Service
public class SettlementService {

    private static final Logger log = LoggerFactory.getLogger(SettlementService.class);

    private final SettlementRepository settlement;
    private final SettlementProperties properties;
    private final TransactionTemplate transactions;
    private final Clock clock;

    public SettlementService(
            SettlementRepository settlement,
            SettlementProperties properties,
            PlatformTransactionManager transactionManager,
            Clock clock) {
        this.settlement = settlement;
        this.properties = properties;
        this.transactions = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    public record Money(long amountMinor, String currency) {}

    public record CycleRates(int interchangeBps, int acquirerFeeBps, int issuerFeeBps) {}

    public record PositionView(
            String reportId,
            String member,
            String role,
            String currency,
            int recordCount,
            Money gross,
            Money interchange,
            Money schemeFees,
            Money net,
            String direction) {}

    public record CycleView(
            String id,
            String businessDate,
            String closedAt,
            CycleRates rates,
            int recordCount,
            List<PositionView> positions,
            List<Money> networkFees) {}

    public record Closed(CycleView cycle, boolean replayed) {}

    /**
     * Closes the open cycle: every accepted, unsettled record, whenever it was cleared. Idempotent by key:
     * the same key returns the cycle it closed. Serialized by an advisory lock, so two closes never take
     * the same records.
     */
    public Closed close(String idempotencyKey) {
        return transactions.execute(status -> {
            settlement.lockClose();
            Optional<UUID> existing = settlement.findCycleByKey(idempotencyKey);
            if (existing.isPresent()) {
                return new Closed(view(existing.get()), true);
            }
            Instant now = clock.instant();
            UUID cycle =
                    settlement.insertCycle(idempotencyKey, LocalDate.ofInstant(now, ZoneOffset.UTC), properties, now);
            int records = settlement.assignRecords(cycle, properties);
            settlement.insertPositions(cycle);
            settlement.enqueueIssuerReports(cycle, now);
            log.info("Settlement cycle {} closed with {} records", cycle, records);
            return new Closed(view(cycle), false);
        });
    }

    public CycleView cycle(String publicId) {
        UUID id = PublicId.decode(PublicId.CYCLE, publicId).orElseThrow(SettlementService::notFound);
        return transactions.execute(status -> view(id));
    }

    public record Page<T>(List<T> data, String nextCursor) {}

    public Page<CycleView> cycles(int limit, String cursor) {
        UUID before = decodeCursor(PublicId.CYCLE, cursor);
        return transactions.execute(status -> {
            List<SettlementRepository.Cycle> rows = settlement.cycles(before, limit + 1);
            List<CycleView> views =
                    rows.stream().limit(limit).map(c -> view(c.id())).toList();
            String next = rows.size() > limit ? views.getLast().id() : null;
            return new Page<>(views, next);
        });
    }

    private CycleView view(UUID id) {
        SettlementRepository.Cycle c = settlement.findCycle(id).orElseThrow(SettlementService::notFound);
        List<SettlementRepository.Position> positions = settlement.positions(id);
        Map<String, Long> fees = new TreeMap<>();
        for (SettlementRepository.Position p : positions) {
            fees.merge(p.currency(), p.schemeFeeMinor(), Long::sum);
        }
        return new CycleView(
                PublicId.encode(PublicId.CYCLE, c.id()),
                c.businessDate().toString(),
                ApiTime.format(c.closedAt()),
                new CycleRates(c.interchangeBps(), c.acquirerFeeBps(), c.issuerFeeBps()),
                c.recordCount(),
                positions.stream()
                        .map(p -> new PositionView(
                                PublicId.encode(PublicId.REPORT, p.id()),
                                p.memberCode(),
                                p.role(),
                                p.currency(),
                                p.recordCount(),
                                new Money(p.grossMinor(), p.currency()),
                                new Money(p.interchangeMinor(), p.currency()),
                                new Money(p.schemeFeeMinor(), p.currency()),
                                new Money(Math.abs(p.netMinor()), p.currency()),
                                p.netMinor() < 0 ? "PAY" : "RECEIVE"))
                        .toList(),
                fees.entrySet().stream()
                        .map(e -> new Money(e.getValue(), e.getKey()))
                        .toList());
    }

    // --- Reports.

    public record Rates(int interchangeBps, int schemeFeeBps) {}

    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    public record ReportLine(
            String clearingId,
            String recordId,
            String originalMessageId,
            Money amount,
            Money interchange,
            Money schemeFee,
            String type,
            String disputeId) {}

    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    public record Report(
            String reportId,
            String cycleId,
            String businessDate,
            String currency,
            Rates rates,
            int recordCount,
            Money gross,
            Money interchange,
            Money schemeFees,
            Money net,
            String direction,
            List<ReportLine> lines) {}

    /** The report for one position, as its member sees it (issuer or acquirer message ids). */
    Report report(UUID positionId, boolean withLines) {
        SettlementRepository.Position p = settlement.findPosition(positionId).orElseThrow(SettlementService::notFound);
        SettlementRepository.Cycle c = settlement.findCycle(p.cycleId()).orElseThrow();
        boolean issuer = p.role().equals("ISSUER");
        List<ReportLine> lines = !withLines
                ? null
                : settlement.lines(p).stream()
                        .map(l -> new ReportLine(
                                PublicId.encode(PublicId.CLEARING, l.clearingId()),
                                issuer ? null : l.acquirerRecordId(),
                                issuer ? RoutingService.issuerMessageId(l.authorizationId()) : l.acquirerMessageId(),
                                new Money(l.amountMinor(), l.currency()),
                                new Money(l.interchangeMinor(), l.currency()),
                                new Money(l.schemeFeeMinor(), l.currency()),
                                l.type(),
                                l.disputeId() == null ? null : PublicId.encode(PublicId.DISPUTE, l.disputeId())))
                        .toList();
        return new Report(
                PublicId.encode(PublicId.REPORT, p.id()),
                PublicId.encode(PublicId.CYCLE, c.id()),
                c.businessDate().toString(),
                p.currency(),
                new Rates(c.interchangeBps(), issuer ? c.issuerFeeBps() : c.acquirerFeeBps()),
                p.recordCount(),
                new Money(p.grossMinor(), p.currency()),
                new Money(p.interchangeMinor(), p.currency()),
                new Money(p.schemeFeeMinor(), p.currency()),
                new Money(Math.abs(p.netMinor()), p.currency()),
                p.netMinor() < 0 ? "PAY" : "RECEIVE",
                lines);
    }

    public Page<Report> acquirerReports(Member acquirer, int limit, String cursor) {
        UUID before = decodeCursor(PublicId.REPORT, cursor);
        return transactions.execute(status -> {
            List<SettlementRepository.Position> rows = settlement.acquirerPositions(acquirer.id(), before, limit + 1);
            List<Report> reports =
                    rows.stream().limit(limit).map(p -> report(p.id(), false)).toList();
            String next = rows.size() > limit ? reports.getLast().reportId() : null;
            return new Page<>(reports, next);
        });
    }

    /** One of the acquirer's own reports; another member's is simply not found. */
    public Report acquirerReport(Member acquirer, String reportId) {
        UUID id = PublicId.decode(PublicId.REPORT, reportId).orElseThrow(SettlementService::notFound);
        return transactions.execute(status -> {
            SettlementRepository.Position p = settlement.findPosition(id).orElseThrow(SettlementService::notFound);
            if (!p.memberId().equals(acquirer.id()) || !p.role().equals("ACQUIRER")) {
                throw notFound();
            }
            return report(id, true);
        });
    }

    private static UUID decodeCursor(String prefix, String cursor) {
        if (cursor == null) {
            return null;
        }
        return PublicId.decode(prefix, cursor)
                .orElseThrow(() -> new ApiException(ErrorCode.VALIDATION_FAILED, "Unknown cursor."));
    }

    private static ApiException notFound() {
        return new ApiException(ErrorCode.NOT_FOUND, "No such settlement cycle or report.");
    }
}
