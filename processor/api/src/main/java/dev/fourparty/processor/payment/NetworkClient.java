package dev.fourparty.processor.payment;

import dev.fourparty.processor.merchant.Merchant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/** The card network's acquirer interface (contracts/network/v1/acquirer.yaml), as the processor uses it. */
public interface NetworkClient {

    /** What came back from an authorization. */
    sealed interface Outcome permits Answered, Unknown, Rejected {}

    /** A valid answer: approved or declined. */
    record Answered(String responseCode, String authorizationCode) implements Outcome {}

    /** No answer, or none that is valid: the network may have authorized (ADR 0025). */
    record Unknown() implements Outcome {}

    /** The network refused the request itself (4xx): nothing was authorized. */
    record Rejected(int status) implements Outcome {}

    Outcome authorize(String messageId, Merchant merchant, PaymentRequest request);

    /** True once the network has accepted the reversal. */
    boolean reverse(String messageId, String originalMessageId, String reason);

    // --- Clearing (ADR 0028).

    /** {@code refund}: a REFUND record giving part of a cleared sale back (ADR 0033); else a SALE. */
    record ClearingRecord(
            String recordId, String originalMessageId, long amountMinor, String currency, boolean refund) {}

    /** The network's answer for one record: ACCEPTED or REJECTED (or a status added later). */
    record RecordResult(String recordId, String status, String clearingId, String reason) {}

    sealed interface ClearingOutcome permits ClearingAnswered, ClearingUnknown, ClearingRefused {}

    record ClearingAnswered(List<RecordResult> records) implements ClearingOutcome {}

    /** No answer (timeout, 5xx, malformed): send the same batch again. */
    record ClearingUnknown() implements ClearingOutcome {}

    /** The network refused the batch itself (4xx): sending it again won't help. */
    record ClearingRefused(int status) implements ClearingOutcome {}

    ClearingOutcome submitClearing(String batchId, List<ClearingRecord> records);

    // --- Settlement reports (ADR 0029).

    record ReportPage(List<String> reportIds, String nextCursor) {}

    record SettlementLine(
            String clearingId,
            String recordId,
            String originalMessageId,
            long amountMinor,
            String currency,
            long interchangeMinor,
            long schemeFeeMinor,
            /** A refund line: its amount and interchange are negative (ADR 0033). */
            boolean refund) {}

    record SettlementReport(
            String reportId,
            String cycleId,
            LocalDate businessDate,
            String currency,
            int interchangeBps,
            int schemeFeeBps,
            int recordCount,
            long grossMinor,
            long interchangeMinor,
            long schemeFeeMinor,
            long netMinor,
            String direction,
            List<SettlementLine> lines) {}

    /** A page of this acquirer's reports, newest first; empty if the network didn't answer. */
    Optional<ReportPage> settlementReports(String cursor);

    /** One report with its lines; empty if the network didn't answer (or doesn't know it). */
    Optional<SettlementReport> settlementReport(String reportId);
}
