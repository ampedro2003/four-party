package dev.fourparty.neobank.settlement;

import dev.fourparty.neobank.error.ApiException;
import dev.fourparty.neobank.error.ErrorCode;
import dev.fourparty.neobank.ledger.LedgerRepository;
import dev.fourparty.neobank.ledger.LedgerService;
import dev.fourparty.neobank.ledger.Posting;
import dev.fourparty.neobank.ledger.TransactionType;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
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
 * Books the network's settlement reports and reconciles them with our clearing (N5 design; ADRs 0029,
 * 0030). One transaction per report, idempotent by its id.
 *
 * <p><b>Booking</b> follows the report, which is the settlement instruction: what we owed the network
 * for cleared payments (gross) is paid, minus the interchange we earn, plus the scheme fees we pay; the
 * net leaves through the settlement bank. <b>Reconciling</b> checks every line against what we cleared
 * (received, same amount) and recomputes its fees; differences are stored for a human, never booked
 * away. A report whose own totals don't add up is refused (400), so the network keeps it and alerts.
 */
@Service
public class SettlementReportService {

    private static final Logger log = LoggerFactory.getLogger(SettlementReportService.class);

    private final SettlementReportRepository reports;
    private final LedgerService ledger;
    private final LedgerRepository ledgerAccounts;
    private final TransactionTemplate transactions;
    private final JsonMapper json;
    private final Clock clock;

    public SettlementReportService(
            SettlementReportRepository reports,
            LedgerService ledger,
            LedgerRepository ledgerAccounts,
            PlatformTransactionManager transactionManager,
            JsonMapper json,
            Clock clock) {
        this.reports = reports;
        this.ledger = ledger;
        this.ledgerAccounts = ledgerAccounts;
        this.transactions = new TransactionTemplate(transactionManager);
        this.json = json;
        this.clock = clock;
    }

    /**
     * A refund line's amount and interchange are negative, its scheme fee positive (ADR 0033). Dispute
     * lines (ADR 0036) name the network's dispute and carry no fees: a chargeback or arbitration is
     * negative (we receive), a representment positive. A type we don't know is booked as the report
     * says and set aside for a human.
     */
    public record Line(
            String clearingId,
            String currency,
            long amountMinor,
            long interchangeMinor,
            long schemeFeeMinor,
            String type,
            String disputeId) {

        static final java.util.Set<String> KNOWN =
                java.util.Set.of("SALE", "REFUND", "CHARGEBACK", "REPRESENTMENT", "ARBITRATION");

        public boolean refund() {
            return type.equals("REFUND");
        }

        public boolean dispute() {
            return type.equals("CHARGEBACK") || type.equals("REPRESENTMENT") || type.equals("ARBITRATION");
        }

        /** Money back to the cardholder: we receive it. */
        public boolean negative() {
            return refund() || type.equals("CHARGEBACK") || type.equals("ARBITRATION");
        }

        boolean known() {
            return KNOWN.contains(type);
        }
    }

    /** Thrown for a report whose money is not all in the report's currency (N5 review). */
    public static ApiException mixedCurrencies(String reportId) {
        return new ApiException(ErrorCode.VALIDATION_FAILED, "Settlement report " + reportId + " mixes currencies.");
    }

    public record Report(
            String reportId,
            String cycleId,
            String businessDate,
            String currency,
            int interchangeBps,
            int schemeFeeBps,
            int recordCount,
            long grossMinor,
            long interchangeMinor,
            long schemeFeeMinor,
            long netMinor,
            String direction,
            List<Line> lines) {}

    /** A line that doesn't agree with our records. */
    public record Difference(String clearingId, String problem) {}

    public void receive(Report report) {
        checkTotals(report);
        transactions.executeWithoutResult(status -> {
            reports.lock(report.reportId());
            if (reports.exists(report.reportId())) {
                return; // booked before
            }
            List<Difference> differences = reconcile(report);
            UUID transaction = book(report);
            reports.insert(
                    report,
                    transaction,
                    differences.isEmpty() ? "MATCHED" : "MISMATCHED",
                    json.writeValueAsString(differences),
                    clock.instant());
            if (differences.isEmpty()) {
                log.info("Settlement report {} booked and matched", report.reportId());
            } else {
                log.error("Settlement report {} booked with differences: {}", report.reportId(), differences);
            }
        });
    }

    /** The report must agree with itself: its totals are the sums of its lines, and net follows. */
    private static void checkTotals(Report r) {
        long gross = 0;
        long interchange = 0;
        long fees = 0;
        for (Line line : r.lines()) {
            gross += line.amountMinor();
            interchange += line.interchangeMinor();
            fees += line.schemeFeeMinor();
        }
        long payable = r.grossMinor() - r.interchangeMinor() + r.schemeFeeMinor();
        boolean consistent = gross == r.grossMinor()
                && interchange == r.interchangeMinor()
                && fees == r.schemeFeeMinor()
                && r.lines().size() == r.recordCount()
                // Every line moves money: positive for a sale or a representment, negative for a refund,
                // a chargeback or an arbitration (ADRs 0033, 0036); an unknown type's sign is its own.
                && r.lines().stream()
                        .allMatch(l -> !l.known()
                                ? l.amountMinor() != 0
                                : l.negative() ? l.amountMinor() < 0 : l.amountMinor() > 0)
                // A type we know carries disputeId exactly when it is a dispute step; a type added later
                // may carry it either way, and is set aside, never refused (issuer.yaml; N6 reviews).
                && r.lines().stream().allMatch(l -> !l.known() || l.dispute() == (l.disputeId() != null))
                && r.lines().stream().allMatch(l -> l.currency().equals(r.currency()))
                && r.netMinor() == Math.abs(payable)
                && r.direction().equals(payable > 0 ? "PAY" : "RECEIVE");
        if (!consistent) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED, "Settlement report " + r.reportId() + " does not add up.");
        }
    }

    private List<Difference> reconcile(Report r) {
        List<Difference> differences = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        Set<String> disputeSteps = new HashSet<>();
        for (Line line : r.lines()) {
            if (!seen.add(line.clearingId())
                    || (line.dispute() && line.known() && !disputeSteps.add(line.disputeId() + "|" + line.type()))) {
                differences.add(new Difference(line.clearingId(), "DUPLICATE_LINE"));
                continue;
            }
            if (!line.known()) {
                differences.add(new Difference(line.clearingId(), "UNKNOWN_TYPE"));
                continue;
            }
            if (line.dispute()) {
                reconcileDispute(r, line, differences);
                continue;
            }
            Optional<SettlementReportRepository.OurClearing> ours = reports.clearing(line.clearingId());
            if (ours.isEmpty()) {
                differences.add(new Difference(line.clearingId(), "NOT_RECEIVED"));
            } else if (ours.get().outcome().equals("UNMATCHED")) {
                differences.add(new Difference(line.clearingId(), "UNMATCHED"));
            } else if (reports.settledInAnotherReport(line.clearingId(), r.reportId())) {
                // Booked anyway, as the report says; invariant 13 still holds, the difference is for a human.
                differences.add(new Difference(line.clearingId(), "ALREADY_SETTLED"));
            } else if (ours.get().refund() != line.refund()
                    || (ours.get().refund()
                                    ? -ours.get().amountMinor()
                                    : ours.get().amountMinor())
                            != line.amountMinor()
                    || !ours.get().currency().equals(line.currency())) {
                differences.add(new Difference(line.clearingId(), "AMOUNT_MISMATCH"));
            }
            long magnitude = Math.abs(line.amountMinor());
            long interchange = fee(magnitude, r.interchangeBps());
            if (line.interchangeMinor() != (line.refund() ? -interchange : interchange)) {
                differences.add(new Difference(line.clearingId(), "INTERCHANGE_MISMATCH"));
            }
            if (line.schemeFeeMinor() != fee(magnitude, r.schemeFeeBps())) {
                differences.add(new Difference(line.clearingId(), "SCHEME_FEE_MISMATCH"));
            }
        }
        return differences;
    }

    /**
     * A dispute line against the posting we made for that dispute step (N6): same amount, signed as it
     * settles, and no interchange or fees (ADR 0036).
     */
    private void reconcileDispute(Report r, Line line, List<Difference> differences) {
        Optional<SettlementReportRepository.OurDisputePosting> ours =
                reports.disputePosting(line.disputeId(), line.type());
        if (ours.isEmpty()) {
            differences.add(new Difference(line.clearingId(), "NOT_RECEIVED"));
        } else if (reports.settledInAnotherReport(line.clearingId(), r.reportId())
                || reports.disputeStepSettledInAnotherReport(line.disputeId(), line.type(), r.reportId())) {
            // Matched by the dispute and its step, not only by clearing id (money review of N6).
            differences.add(new Difference(line.clearingId(), "ALREADY_SETTLED"));
        } else if ((line.negative() ? -ours.get().amountMinor() : ours.get().amountMinor()) != line.amountMinor()
                || !ours.get().currency().equals(line.currency())) {
            differences.add(new Difference(line.clearingId(), "AMOUNT_MISMATCH"));
        }
        if (line.interchangeMinor() != 0) {
            differences.add(new Difference(line.clearingId(), "INTERCHANGE_MISMATCH"));
        }
        if (line.schemeFeeMinor() != 0) {
            differences.add(new Difference(line.clearingId(), "SCHEME_FEE_MISMATCH"));
        }
    }

    /** The network's rule (ADR 0029): basis points of the amount, rounded half up to a minor unit. */
    static long fee(long amountMinor, int bps) {
        return (amountMinor * bps + 5000) / 10000;
    }

    /**
     * Gross and interchange are signed (refunds, ADR 0033): what we owe the network goes down by gross
     * (up, when refunds were larger), interchange income up by interchange (down, likewise).
     */
    private UUID book(Report r) {
        String ccy = r.currency();
        List<Posting> postings = new ArrayList<>();
        UUID network = internal("NETWORK_SETTLEMENT_", ccy);
        if (r.grossMinor() > 0) {
            postings.add(Posting.forcedDebit(network, r.grossMinor(), ccy));
        } else if (r.grossMinor() < 0) {
            postings.add(Posting.forcedCredit(network, -r.grossMinor(), ccy));
        }
        UUID income = internal("INTERCHANGE_INCOME_", ccy);
        if (r.interchangeMinor() > 0) {
            postings.add(Posting.credit(income, r.interchangeMinor(), ccy));
        } else if (r.interchangeMinor() < 0) {
            postings.add(Posting.forcedDebit(income, -r.interchangeMinor(), ccy));
        }
        if (r.schemeFeeMinor() > 0) {
            postings.add(Posting.forcedDebit(internal("SCHEME_FEES_", ccy), r.schemeFeeMinor(), ccy));
        }
        if (r.netMinor() > 0) {
            UUID bank = internal("SETTLEMENT_BANK_", ccy);
            postings.add(
                    r.direction().equals("PAY")
                            ? Posting.credit(bank, r.netMinor(), ccy)
                            : Posting.forcedDebit(bank, r.netMinor(), ccy));
        }
        return ledger.post(TransactionType.CARD_SETTLEMENT, "Card settlement " + r.businessDate(), postings);
    }

    private UUID internal(String prefix, String currency) {
        // Our gap, not the network's: a 500, so the network keeps the report and retries (N5 review).
        return ledgerAccounts
                .findInternalAccount(prefix + currency)
                .orElseThrow(() -> new IllegalStateException("No " + prefix + currency + " account (N7)"));
    }
}
