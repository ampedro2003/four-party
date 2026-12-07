package dev.fourparty.processor.settlement;

import dev.fourparty.processor.clearing.ClearingService;
import dev.fourparty.processor.payment.NetworkClient;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Settlement intake (ADR 0031): reads the network's settlement reports for this acquirer, books each
 * once, and pays the merchants.
 *
 * <p>For each new report, in one transaction: reconcile every line against the payment it names, post
 * one SETTLEMENT ledger transaction as the report says (the net in through the settlement bank, the
 * network's charges to their expense accounts, each line to its merchant minus the merchant service
 * charge, which is our revenue; a line we can't pay out to SUSPENSE), mark the payments SETTLED, and
 * pay each merchant what the report credited it (one PAYOUT per merchant, through a bank that pays at
 * once, ADR 0015). Differences are stored with the report for a human, never booked away. A report
 * that contradicts itself is not booked: it is logged as an alert and read again next time.
 */
@Service
public class SettlementService {

    private static final Logger log = LoggerFactory.getLogger(SettlementService.class);

    /** How far back one poll pages through the network's list (50 reports a page). */
    static final int MAX_PAGES = 20;

    private final SettlementRepository reports;
    private final Ledger ledger;
    private final NetworkClient network;
    private final TransactionTemplate transactions;
    private final JsonMapper json;
    private final Clock clock;

    SettlementService(
            SettlementRepository reports,
            Ledger ledger,
            NetworkClient network,
            PlatformTransactionManager transactionManager,
            JsonMapper json,
            Clock clock) {
        this.reports = reports;
        this.ledger = ledger;
        this.network = network;
        this.transactions = new TransactionTemplate(transactionManager);
        this.json = json;
        this.clock = clock;
    }

    /** A report booked by this poll. */
    public record Booked(String reportId, String reconciliation, int payouts) {}

    /** One line that doesn't agree with our records. */
    public record Difference(String clearingId, String problem) {}

    /**
     * Reads the newest reports until one we know (booked or rejected), then books the new ones, oldest
     * first. Books nothing unless the listing reached a known report or the end of the list, so an
     * older report is never left behind a newer one. Stops at the first report it can't read or book
     * (logged as an alert), and the next poll starts again from there. Returns what it booked.
     */
    public List<Booked> poll() {
        List<String> unseen = new ArrayList<>();
        String cursor = null;
        boolean complete = false;
        page:
        for (int page = 0; page < MAX_PAGES; page++) {
            Optional<NetworkClient.ReportPage> listed = network.settlementReports(cursor);
            if (listed.isEmpty()) {
                log.warn("The network didn't list settlement reports; trying next poll");
                return List.of();
            }
            for (String id : listed.get().reportIds()) {
                if (reports.known(id)) {
                    complete = true;
                    break page;
                }
                unseen.add(id);
            }
            cursor = listed.get().nextCursor();
            if (cursor == null) {
                complete = true;
                break;
            }
        }
        if (!complete) {
            log.error(
                    "ALERT: more than {} unbooked settlement reports; booking none until a human looks", unseen.size());
            return List.of();
        }
        List<Booked> booked = new ArrayList<>();
        for (String id : unseen.reversed()) {
            Optional<NetworkClient.SettlementReport> report = network.settlementReport(id);
            if (report.isEmpty()) {
                log.warn("Settlement report {} couldn't be read; trying next poll", id);
                break;
            }
            try {
                book(report.get()).ifPresent(booked::add);
            } catch (RuntimeException e) {
                log.error("ALERT: settlement report {} couldn't be booked; trying next poll", id, e);
                break;
            }
        }
        return booked;
    }

    Optional<Booked> book(NetworkClient.SettlementReport report) {
        String rejection = !addsUp(report)
                ? "DOES_NOT_ADD_UP"
                : !ledger.settlesIn(report.currency()) ? "UNSUPPORTED_CURRENCY" : null;
        if (rejection != null) {
            // Reports never change: reading it again won't help. Kept for a human, and known to the poller.
            log.error("ALERT: settlement report {} not booked: {}", report.reportId(), rejection);
            transactions.executeWithoutResult(status -> reports.reject(report.reportId(), rejection, clock.instant()));
            return Optional.empty();
        }
        return transactions.execute(status -> {
            reports.lock(report.reportId());
            if (reports.exists(report.reportId())) {
                return Optional.<Booked>empty();
            }
            return Optional.of(bookLocked(report));
        });
    }

    /** The report agrees with itself: totals are the sums of its lines, and the net follows. */
    static boolean addsUp(NetworkClient.SettlementReport r) {
        long gross = 0;
        long interchange = 0;
        long fees = 0;
        for (NetworkClient.SettlementLine l : r.lines()) {
            gross += l.amountMinor();
            interchange += l.interchangeMinor();
            fees += l.schemeFeeMinor();
        }
        long receivable = r.grossMinor() - r.interchangeMinor() - r.schemeFeeMinor();
        return !r.lines().isEmpty()
                && r.lines().size() == r.recordCount()
                && r.lines().stream().allMatch(l -> l.currency().equals(r.currency()) && l.amountMinor() > 0)
                && gross == r.grossMinor()
                && interchange == r.interchangeMinor()
                && fees == r.schemeFeeMinor()
                && r.netMinor() == Math.abs(receivable)
                && r.direction().equals(receivable >= 0 ? "RECEIVE" : "PAY");
    }

    /** The network's fee rule (ADR 0029), which we use for our own charge too. */
    static long fee(long amountMinor, int bps) {
        return (amountMinor * bps + 5000) / 10000;
    }

    /** What one merchant gets from this report. */
    private static final class MerchantShare {
        long creditMinor;
        int payments;
        UUID payout;
    }

    /** What one line pays: a merchant's payment (with our charge), or SUSPENSE (no payment). */
    private record Decision(SettlementRepository.PaymentForLine payment, long mscMinor) {}

    private Booked bookLocked(NetworkClient.SettlementReport r) {
        Instant now = clock.instant();
        String ccy = r.currency();
        reports.lockPayments(r.lines().stream()
                .map(l -> paymentId(l.recordId()))
                .flatMap(Optional::stream)
                .sorted()
                .distinct()
                .toList());
        List<Difference> differences = new ArrayList<>();
        List<Decision> decisions = new ArrayList<>();
        Map<UUID, MerchantShare> shares = new LinkedHashMap<>();
        Set<String> seen = new HashSet<>();
        long msc = 0;
        long suspenseMinor = 0;
        for (NetworkClient.SettlementLine line : r.lines()) {
            Optional<SettlementRepository.PaymentForLine> payment = payable(r, line, seen, differences, now);
            if (payment.isEmpty()) {
                decisions.add(new Decision(null, 0));
                suspenseMinor += line.amountMinor();
                continue;
            }
            long charge = fee(line.amountMinor(), payment.get().mscBps());
            MerchantShare share = shares.computeIfAbsent(payment.get().merchantId(), m -> new MerchantShare());
            share.creditMinor += line.amountMinor() - charge;
            share.payments++;
            decisions.add(new Decision(payment.get(), charge));
            msc += charge;
        }

        List<Ledger.Entry> entries = new ArrayList<>();
        UUID bank = ledger.internal("SETTLEMENT_BANK_" + ccy);
        // The bank account is an asset: money coming in is a debit.
        entries.add(new Ledger.Entry(bank, r.direction().equals("RECEIVE") ? -r.netMinor() : r.netMinor(), ccy));
        entries.add(new Ledger.Entry(ledger.internal("INTERCHANGE_EXPENSE_" + ccy), -r.interchangeMinor(), ccy));
        entries.add(new Ledger.Entry(ledger.internal("SCHEME_FEES_" + ccy), -r.schemeFeeMinor(), ccy));
        entries.add(new Ledger.Entry(ledger.internal("PROCESSOR_REVENUE_" + ccy), msc, ccy));
        entries.add(new Ledger.Entry(ledger.internal("SUSPENSE_" + ccy), suspenseMinor, ccy));
        Map<UUID, UUID> accounts = new LinkedHashMap<>();
        for (Map.Entry<UUID, MerchantShare> share : shares.entrySet()) {
            UUID account = ledger.merchant(share.getKey(), ccy);
            accounts.put(share.getKey(), account);
            entries.add(new Ledger.Entry(account, share.getValue().creditMinor, ccy));
        }
        UUID settlement =
                ledger.post("SETTLEMENT", "Settlement " + r.reportId() + " " + r.businessDate(), entries, now);
        String reconciliation = differences.isEmpty() ? "MATCHED" : "MISMATCHED";
        reports.insertReport(r, reconciliation, json.writeValueAsString(differences), settlement, now);

        int payouts = 0;
        for (Map.Entry<UUID, MerchantShare> e : shares.entrySet()) {
            MerchantShare share = e.getValue();
            if (share.creditMinor > 0) {
                UUID txn = ledger.post(
                        "PAYOUT",
                        "Payout of " + r.reportId(),
                        List.of(
                                new Ledger.Entry(accounts.get(e.getKey()), -share.creditMinor, ccy),
                                new Ledger.Entry(bank, share.creditMinor, ccy)),
                        now);
                share.payout = reports.insertPayout(
                        e.getKey(), r.reportId(), share.creditMinor, ccy, share.payments, txn, now);
                payouts++;
            }
        }
        for (int i = 0; i < r.lines().size(); i++) {
            NetworkClient.SettlementLine line = r.lines().get(i);
            Decision decision = decisions.get(i);
            if (decision.payment() == null) {
                reports.insertLine(r.reportId(), i + 1, line, null, null, 0);
                continue;
            }
            UUID paymentId = decision.payment().id();
            UUID payout = shares.get(decision.payment().merchantId()).payout;
            reports.insertLine(r.reportId(), i + 1, line, paymentId, payout, decision.mscMinor());
            if (!reports.markSettled(paymentId, r.reportId(), now)) {
                throw new IllegalStateException("Payment " + paymentId + " changed while settling");
            }
        }
        if (differences.isEmpty()) {
            log.info("Settlement report {} booked and matched; {} payouts", r.reportId(), payouts);
        } else {
            log.error("Settlement report {} booked with differences: {}", r.reportId(), differences);
        }
        return new Booked(r.reportId(), reconciliation, payouts);
    }

    /**
     * The payment a line pays, if the merchant can be paid for it: one of ours, captured, accepted by
     * the network under this clearing id, and not settled before. Anything else is a difference and the
     * line goes to SUSPENSE. Amount and fee differences are flagged but paid as the report says: the
     * report is what the network moves.
     */
    private Optional<SettlementRepository.PaymentForLine> payable(
            NetworkClient.SettlementReport r,
            NetworkClient.SettlementLine line,
            Set<String> seen,
            List<Difference> differences,
            Instant now) {
        String clearingId = line.clearingId();
        if (!seen.add(clearingId)) {
            differences.add(new Difference(clearingId, "DUPLICATE_LINE"));
            return Optional.empty();
        }
        if (line.interchangeMinor() != fee(line.amountMinor(), r.interchangeBps())) {
            differences.add(new Difference(clearingId, "INTERCHANGE_MISMATCH"));
        }
        if (line.schemeFeeMinor() != fee(line.amountMinor(), r.schemeFeeBps())) {
            differences.add(new Difference(clearingId, "SCHEME_FEE_MISMATCH"));
        }
        Optional<SettlementRepository.PaymentForLine> payment =
                paymentId(line.recordId()).flatMap(reports::payment);
        if (payment.isEmpty()) {
            differences.add(new Difference(clearingId, "UNKNOWN_PAYMENT"));
            return Optional.empty();
        }
        SettlementRepository.PaymentForLine p = payment.get();
        if (p.clearingId() == null && "SUBMITTED".equals(p.clearingStatus())) {
            // Our batch's answer was lost, but the network accepted and settled the record: the line,
            // naming our record id, is the answer (money review of PR5).
            if (!reports.acceptFromReport(p.id(), clearingId, now)) {
                throw new IllegalStateException("Payment " + p.id() + " changed while settling");
            }
            log.warn(
                    "Payment {} learned its clearing id {} from settlement report {}",
                    p.id(),
                    clearingId,
                    r.reportId());
            p = new SettlementRepository.PaymentForLine(
                    p.id(),
                    p.merchantId(),
                    p.status(),
                    p.capturedAmountMinor(),
                    p.currency(),
                    "ACCEPTED",
                    clearingId,
                    p.mscBps());
            payment = Optional.of(p);
        }
        if (!clearingId.equals(p.clearingId())) {
            differences.add(new Difference(clearingId, "CLEARING_ID_MISMATCH"));
            return Optional.empty();
        }
        if (!p.status().equals("CAPTURED") || reports.settledInAnotherReport(clearingId, r.reportId())) {
            differences.add(new Difference(clearingId, "ALREADY_SETTLED"));
            return Optional.empty();
        }
        if (!p.currency().equals(line.currency()) || p.capturedAmountMinor().longValue() != line.amountMinor()) {
            differences.add(new Difference(clearingId, "AMOUNT_MISMATCH"));
        }
        return payment;
    }

    // --- Payouts, for the merchant API.

    public record Payout(
            UUID id,
            String reportId,
            java.time.LocalDate businessDate,
            long amountMinor,
            String currency,
            int paymentCount,
            String status,
            Instant createdAt,
            Instant paidAt) {}

    /** One payment in a payout: what was settled, our charge, and what the merchant got. */
    public record PayoutPayment(UUID paymentId, long amountMinor, long feeMinor) {}

    public List<Payout> payouts(UUID merchantId) {
        return reports.payouts(merchantId, 50).stream()
                .map(SettlementService::payout)
                .toList();
    }

    public Optional<Payout> payout(UUID merchantId, UUID payoutId) {
        return reports.payout(merchantId, payoutId).map(SettlementService::payout);
    }

    public List<PayoutPayment> payoutPayments(UUID payoutId) {
        return reports.payoutLines(payoutId).stream()
                .map(l -> new PayoutPayment(l.paymentId(), l.amountMinor(), l.mscMinor()))
                .toList();
    }

    private static Payout payout(SettlementRepository.PayoutRow p) {
        return new Payout(
                p.id(),
                p.reportId(),
                p.businessDate(),
                p.amountMinor(),
                p.currency(),
                p.paymentCount(),
                p.status(),
                p.createdAt(),
                p.paidAt());
    }

    private static Optional<UUID> paymentId(String recordId) {
        String prefix = ClearingService.recordId(new UUID(0, 0)).substring(0, 4);
        if (!recordId.startsWith(prefix)) {
            return Optional.empty();
        }
        try {
            return Optional.of(UUID.fromString(recordId.substring(prefix.length())));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
