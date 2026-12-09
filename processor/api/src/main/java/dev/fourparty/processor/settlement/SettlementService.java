package dev.fourparty.processor.settlement;

import dev.fourparty.processor.clearing.ClearingService;
import dev.fourparty.processor.dispute.DisputeService;
import dev.fourparty.processor.payment.NetworkClient;
import dev.fourparty.processor.payment.PaymentEvents;
import dev.fourparty.processor.webhook.WebhookEvents;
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
    private final DisputeService disputes;
    private final Ledger ledger;
    private final NetworkClient network;
    private final PaymentEvents paymentEvents;
    private final WebhookEvents events;
    private final TransactionTemplate transactions;
    private final JsonMapper json;
    private final Clock clock;

    SettlementService(
            SettlementRepository reports,
            DisputeService disputes,
            Ledger ledger,
            NetworkClient network,
            PaymentEvents paymentEvents,
            WebhookEvents events,
            PlatformTransactionManager transactionManager,
            JsonMapper json,
            Clock clock) {
        this.reports = reports;
        this.disputes = disputes;
        this.ledger = ledger;
        this.network = network;
        this.paymentEvents = paymentEvents;
        this.events = events;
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
        // Disputes first, so a report's dispute lines name disputes we know (PR7). If that fails,
        // reports are still booked: a line of a dispute we don't know goes to SUSPENSE, and so does
        // every later step of it (EARLIER_STEP_UNSETTLED), so the merchant is never moved twice.
        pollDisputes();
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
                knowDisputesOf(report.get());
                book(report.get()).ifPresent(booked::add);
            } catch (RuntimeException e) {
                log.error("ALERT: settlement report {} couldn't be booked; trying next poll", id, e);
                break;
            }
        }
        return booked;
    }

    private void pollDisputes() {
        try {
            disputes.poll();
        } catch (RuntimeException e) {
            log.error("ALERT: dispute changes couldn't be applied; booking settlement reports anyway", e);
        }
    }

    /**
     * Before booking, polls disputes again if the report names one we don't know: it may have opened
     * after the first poll and before the report's cycle closed.
     */
    private void knowDisputesOf(NetworkClient.SettlementReport report) {
        boolean unknown = report.lines().stream()
                .anyMatch(l ->
                        l.disputeId() != null && reports.dispute(l.disputeId()).isEmpty());
        if (unknown) {
            pollDisputes();
        }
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
                // Every line moves money, signed by its type (ADRs 0033, 0036); a type added later is
                // signed by its amount, which acquirer.yaml says is authoritative.
                && r.lines().stream().allMatch(l -> l.currency().equals(r.currency()) && signedAsItsType(l))
                && gross == r.grossMinor()
                && interchange == r.interchangeMinor()
                && fees == r.schemeFeeMinor()
                && r.netMinor() == Math.abs(receivable)
                && r.direction().equals(receivable >= 0 ? "RECEIVE" : "PAY");
    }

    static final java.util.Set<String> DISPUTE_STEPS = java.util.Set.of("CHARGEBACK", "REPRESENTMENT", "ARBITRATION");

    private static boolean signedAsItsType(NetworkClient.SettlementLine l) {
        return switch (l.type()) {
            case "SALE", "REPRESENTMENT" -> l.amountMinor() > 0;
            case "REFUND", "CHARGEBACK", "ARBITRATION" -> l.amountMinor() < 0;
            default -> l.amountMinor() != 0;
        };
    }

    /** The network's fee rule (ADR 0029), which we use for our own charge too. */
    static long fee(long amountMinor, int bps) {
        return (amountMinor * bps + 5000) / 10000;
    }

    /** What one merchant gets from this report: negative when its refunds outweigh its sales. */
    private static final class MerchantShare {
        long creditMinor;
        int lines;
        UUID payout;
    }

    /**
     * What one line pays: a merchant's payment (with our charge), a merchant's refund (no charge: we keep
     * the one on the sale, ADR 0033), a step of a dispute of one (no charge, PR7), or SUSPENSE (none).
     */
    private record Decision(
            SettlementRepository.PaymentForLine payment,
            SettlementRepository.RefundForLine refund,
            SettlementRepository.DisputeForLine dispute,
            long mscMinor) {
        UUID merchantId() {
            return payment != null ? payment.merchantId() : refund != null ? refund.merchantId() : dispute.merchantId();
        }
    }

    private Booked bookLocked(NetworkClient.SettlementReport r) {
        Instant now = clock.instant();
        String ccy = r.currency();
        reports.lockPayments(r.lines().stream()
                .map(l -> paymentId(l.recordId()))
                .flatMap(Optional::stream)
                .sorted()
                .distinct()
                .toList());
        reports.lockRefunds(r.lines().stream()
                .map(l -> refundId(l.recordId()))
                .flatMap(Optional::stream)
                .sorted()
                .distinct()
                .toList());
        List<Difference> differences = new ArrayList<>();
        List<Decision> decisions = new ArrayList<>();
        Map<UUID, MerchantShare> shares = new LinkedHashMap<>();
        Set<String> seen = new HashSet<>();
        // What this report has paid so far ("sale:<payment>", "<dispute>:<step>"): a dispute step may
        // follow the step it undoes in the same report (the network lists records as they happened).
        Set<String> paidHere = new HashSet<>();
        long msc = 0;
        long suspenseMinor = 0;
        for (NetworkClient.SettlementLine line : r.lines()) {
            Decision decision;
            if (!line.type().equals("SALE") && !line.refund() && !DISPUTE_STEPS.contains(line.type())) {
                // A type added after us: booked as reported, to SUSPENSE, for a human (acquirer.yaml).
                seen.add(line.clearingId());
                differences.add(new Difference(line.clearingId(), "UNKNOWN_TYPE"));
                decision = null;
            } else if (DISPUTE_STEPS.contains(line.type())) {
                decision = disputable(line, seen, paidHere, differences)
                        .map(dispute -> new Decision(null, null, dispute, 0))
                        .orElse(null);
            } else if (refundId(line.recordId()).isPresent()) {
                decision = refundable(r, line, seen, differences, now)
                        .map(refund -> new Decision(null, refund, null, 0))
                        .orElse(null);
            } else {
                decision = payable(r, line, seen, differences, now)
                        .map(payment -> new Decision(payment, null, null, fee(line.amountMinor(), payment.mscBps())))
                        .orElse(null);
            }
            if (decision == null) {
                decisions.add(null);
                suspenseMinor += line.amountMinor();
                continue;
            }
            MerchantShare share = shares.computeIfAbsent(decision.merchantId(), m -> new MerchantShare());
            share.creditMinor += line.amountMinor() - decision.mscMinor();
            if (decision.payment() != null || decision.dispute() != null) {
                // A payout's paymentCount counts the payments it moves: sales and dispute steps (so a
                // payout of a representment alone counts one). Refunds are listed apart.
                share.lines++;
            }
            decisions.add(decision);
            msc += decision.mscMinor();
            if (decision.payment() != null) {
                paidHere.add("sale:" + decision.payment().id());
            } else if (decision.dispute() != null) {
                paidHere.add(decision.dispute().id() + ":" + line.type());
            }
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

        // A payout is the merchant's balance, when positive: this report's share less anything its
        // refunds left it owing before (carried). A negative balance waits for later sales (ADR 0033).
        int payouts = 0;
        for (Map.Entry<UUID, MerchantShare> e : shares.entrySet()) {
            MerchantShare share = e.getValue();
            long balance = ledger.balance(accounts.get(e.getKey()));
            if (share.creditMinor > 0 && balance > 0) {
                UUID txn = ledger.post(
                        "PAYOUT",
                        "Payout of " + r.reportId(),
                        List.of(
                                new Ledger.Entry(accounts.get(e.getKey()), -balance, ccy),
                                new Ledger.Entry(bank, balance, ccy)),
                        now);
                share.payout = reports.insertPayout(
                        e.getKey(),
                        r.reportId(),
                        balance,
                        ccy,
                        share.lines,
                        Math.max(0, share.creditMinor - balance),
                        txn,
                        now);
                payouts++;
            } else if (balance < 0) {
                log.warn(
                        "Merchant {} owes {} after report {}; netted from later payouts",
                        e.getKey(),
                        -balance,
                        r.reportId());
            }
        }
        for (int i = 0; i < r.lines().size(); i++) {
            NetworkClient.SettlementLine line = r.lines().get(i);
            Decision decision = decisions.get(i);
            if (decision == null) {
                reports.insertLine(r.reportId(), i + 1, line, null, null, null, null, 0);
                continue;
            }
            UUID payout = shares.get(decision.merchantId()).payout;
            if (decision.dispute() != null) {
                reports.insertLine(
                        r.reportId(),
                        i + 1,
                        line,
                        null,
                        null,
                        decision.dispute().id(),
                        payout,
                        0);
                continue;
            }
            if (decision.refund() != null) {
                UUID refundId = decision.refund().id();
                reports.insertLine(r.reportId(), i + 1, line, null, refundId, null, payout, 0);
                if (!reports.markRefundSucceeded(refundId, r.reportId(), now)) {
                    throw new IllegalStateException("Refund " + refundId + " changed while settling");
                }
                paymentEvents.emitRefund(refundId, WebhookEvents.REFUND_SUCCEEDED, now);
                continue;
            }
            UUID paymentId = decision.payment().id();
            reports.insertLine(r.reportId(), i + 1, line, paymentId, null, null, payout, decision.mscMinor());
            if (!reports.markSettled(paymentId, r.reportId(), now)) {
                throw new IllegalStateException("Payment " + paymentId + " changed while settling");
            }
            paymentEvents.emit(decision.merchantId(), paymentId, WebhookEvents.PAYMENT_SETTLED, now);
        }
        for (MerchantShare share : shares.values()) {
            if (share.payout != null) {
                SettlementRepository.PayoutRow row =
                        reports.payoutById(share.payout).orElseThrow();
                events.record(
                        row.merchantId(),
                        WebhookEvents.PAYOUT_PAID,
                        PayoutController.PayoutResponse.from(payout(row), null),
                        now);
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
        checkFees(r, line, differences);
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
        if (line.refund()
                || !p.currency().equals(line.currency())
                || p.capturedAmountMinor().longValue() != line.amountMinor()) {
            differences.add(new Difference(clearingId, "AMOUNT_MISMATCH"));
        }
        return payment;
    }

    /** Fees are basis points of the amount's size; a refund's interchange comes back, so it is negative. */
    private static void checkFees(
            NetworkClient.SettlementReport r, NetworkClient.SettlementLine line, List<Difference> differences) {
        long size = Math.abs(line.amountMinor());
        long interchange = fee(size, r.interchangeBps());
        if (line.interchangeMinor() != (line.refund() ? -interchange : interchange)) {
            differences.add(new Difference(line.clearingId(), "INTERCHANGE_MISMATCH"));
        }
        if (line.schemeFeeMinor() != fee(size, r.schemeFeeBps())) {
            differences.add(new Difference(line.clearingId(), "SCHEME_FEE_MISMATCH"));
        }
    }

    /**
     * The refund a line settles, if the merchant can be debited for it (ADR 0033): one of ours, accepted
     * under this clearing id, not settled before. The same rules as {@link #payable}, mirrored.
     */
    private Optional<SettlementRepository.RefundForLine> refundable(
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
        checkFees(r, line, differences);
        Optional<SettlementRepository.RefundForLine> found =
                refundId(line.recordId()).flatMap(reports::refund);
        if (found.isEmpty()) {
            differences.add(new Difference(clearingId, "UNKNOWN_PAYMENT"));
            return Optional.empty();
        }
        SettlementRepository.RefundForLine refund = found.get();
        if (refund.clearingId() == null && "SUBMITTED".equals(refund.clearingStatus())) {
            if (!reports.acceptRefundFromReport(refund.id(), clearingId, now)) {
                throw new IllegalStateException("Refund " + refund.id() + " changed while settling");
            }
            log.warn(
                    "Refund {} learned its clearing id {} from settlement report {}",
                    refund.id(),
                    clearingId,
                    r.reportId());
            refund = new SettlementRepository.RefundForLine(
                    refund.id(),
                    refund.merchantId(),
                    refund.paymentId(),
                    refund.status(),
                    refund.amountMinor(),
                    refund.currency(),
                    "ACCEPTED",
                    clearingId);
        }
        if (!clearingId.equals(refund.clearingId())) {
            differences.add(new Difference(clearingId, "CLEARING_ID_MISMATCH"));
            return Optional.empty();
        }
        if (!refund.status().equals("PENDING") || reports.settledInAnotherReport(clearingId, r.reportId())) {
            differences.add(new Difference(clearingId, "ALREADY_SETTLED"));
            return Optional.empty();
        }
        if (!line.refund()
                || !refund.currency().equals(line.currency())
                || line.amountMinor() != -refund.amountMinor()) {
            // Never debit the merchant more (or less) than it refunded: the line waits in SUSPENSE.
            differences.add(new Difference(clearingId, "AMOUNT_MISMATCH"));
            return Optional.empty();
        }
        return Optional.of(refund);
    }

    /**
     * The dispute a line settles a step of, if the merchant can be charged or paid for it (PR7): one of
     * ours with a payment, the line's amount exactly the dispute's (negative for a chargeback or an
     * arbitration, positive for a representment), and the step not paid before. Anything else goes to
     * SUSPENSE: the merchant is never charged more than its payment's dispute. Interchange and fees must
     * be zero (ADR 0036); a difference there is flagged, and the line is paid as reported.
     */
    private Optional<SettlementRepository.DisputeForLine> disputable(
            NetworkClient.SettlementLine line, Set<String> seen, Set<String> paidHere, List<Difference> differences) {
        String clearingId = line.clearingId();
        if (!seen.add(clearingId)) {
            differences.add(new Difference(clearingId, "DUPLICATE_LINE"));
            return Optional.empty();
        }
        if (line.interchangeMinor() != 0) {
            differences.add(new Difference(clearingId, "INTERCHANGE_MISMATCH"));
        }
        if (line.schemeFeeMinor() != 0) {
            differences.add(new Difference(clearingId, "SCHEME_FEE_MISMATCH"));
        }
        Optional<SettlementRepository.DisputeForLine> found = reports.dispute(line.disputeId());
        if (found.isEmpty()) {
            differences.add(new Difference(clearingId, "UNKNOWN_DISPUTE"));
            return Optional.empty();
        }
        SettlementRepository.DisputeForLine d = found.get();
        if (d.merchantId() == null) {
            differences.add(new Difference(clearingId, "UNKNOWN_PAYMENT"));
            return Optional.empty();
        }
        if (reports.disputeStepSettled(d.id(), line.type())) {
            differences.add(new Difference(clearingId, "ALREADY_SETTLED"));
            return Optional.empty();
        }
        // Each step undoes the one before it, so the merchant is moved only if that one moved it: no
        // representment for a chargeback it never paid, no chargeback of a sale it was never paid.
        boolean earlierPaid = switch (line.type()) {
            case "CHARGEBACK" -> paidHere.contains("sale:" + d.paymentId()) || reports.salePaid(d.paymentId());
            case "REPRESENTMENT" ->
                paidHere.contains(d.id() + ":CHARGEBACK") || reports.disputeStepSettled(d.id(), "CHARGEBACK");
            case "ARBITRATION" ->
                paidHere.contains(d.id() + ":REPRESENTMENT") || reports.disputeStepSettled(d.id(), "REPRESENTMENT");
            default -> true;
        };
        if (!earlierPaid) {
            differences.add(new Difference(clearingId, "EARLIER_STEP_UNSETTLED"));
            return Optional.empty();
        }
        long expected = line.type().equals("REPRESENTMENT") ? d.amountMinor() : -d.amountMinor();
        if (line.amountMinor() != expected || !d.currency().equals(line.currency())) {
            differences.add(new Difference(clearingId, "AMOUNT_MISMATCH"));
            return Optional.empty();
        }
        return found;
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
            Instant paidAt,
            /** What earlier refunds left the merchant owing, taken from this payout (ADR 0033). */
            long carriedMinor) {}

    /**
     * One line of a payout: a payment (what was settled, our charge, what the merchant got), or a refund
     * of one (negative amount, no charge).
     */
    public record PayoutPayment(
            UUID paymentId, UUID refundId, UUID disputeId, String type, long amountMinor, long feeMinor) {}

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
                .map(l -> new PayoutPayment(
                        l.paymentId(), l.refundId(), l.disputeId(), l.type(), l.amountMinor(), l.mscMinor()))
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
                p.paidAt(),
                p.carriedMinor());
    }

    private static Optional<UUID> refundId(String recordId) {
        String prefix = "ref-";
        if (!recordId.startsWith(prefix)) {
            return Optional.empty();
        }
        try {
            return Optional.of(UUID.fromString(recordId.substring(prefix.length())));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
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
