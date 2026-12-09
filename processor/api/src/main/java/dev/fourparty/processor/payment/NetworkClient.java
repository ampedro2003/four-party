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
            /** SALE, REFUND, CHARGEBACK, REPRESENTMENT, ARBITRATION, or a type added later. */
            String type,
            /** The network's dispute id ({@code dsp_…}) on a dispute line; null otherwise. */
            String disputeId) {

        /** A refund line: its amount and interchange are negative (ADR 0033). */
        public boolean refund() {
            return "REFUND".equals(type);
        }

        /** A dispute step: no interchange, no fees; CHARGEBACK and ARBITRATION negative (ADR 0036). */
        public boolean dispute() {
            return disputeId != null;
        }
    }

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

    // --- Disputes (ADR 0036): the network owns them; we poll their changes and answer.

    /**
     * A dispute as the network shows it to this acquirer (issuer-api.yaml {@code Dispute}).
     * {@code originalMessageId} is our own message id for the sale's authorization.
     */
    record NetworkDispute(
            String id,
            String originalMessageId,
            long amountMinor,
            String currency,
            String reasonCode,
            String note,
            String status,
            String evidence,
            String outcome,
            String closedReason,
            java.time.Instant respondBy,
            long sequence,
            java.time.Instant createdAt) {}

    record DisputeChanges(List<NetworkDispute> disputes, long nextAfter) {}

    /** This acquirer's disputes changed after {@code after}, oldest change first; empty if no answer. */
    Optional<DisputeChanges> disputeChanges(long after, int limit);

    /** What the network said to an answer (accept, represent). */
    sealed interface DisputeAnswer permits DisputeDone, DisputeRefused, DisputeUnavailable {}

    record DisputeDone(NetworkDispute dispute) implements DisputeAnswer {}

    /** A 4xx: the network won't (409 INVALID_TRANSITION: the dispute moved on, or the deadline passed). */
    record DisputeRefused(int status, String code) implements DisputeAnswer {}

    /** No answer, a 5xx, or one we couldn't read: safe to try again. */
    record DisputeUnavailable() implements DisputeAnswer {}

    DisputeAnswer acceptDispute(String disputeId);

    DisputeAnswer representDispute(String disputeId, String evidence);

    // --- Network tokens (ADR 0042): how a customer's card is saved without keeping its number.

    /** A token the network issued to this processor (acquirer.yaml {@code NetworkToken}). */
    record NetworkToken(String id, String token, String last4, int expMonth, int expYear) {
        @Override
        public String toString() {
            return "NetworkToken[" + id + ", ••" + last4 + "]";
        }
    }

    /**
     * A token for this card, once per {@code requestId} (the same id again returns the same token).
     * Empty if the network didn't give one, for whatever reason: the card just isn't saved.
     */
    Optional<NetworkToken> provisionToken(String requestId, String pan, int expMonth, int expYear);

    /** True once the network has deleted the token (or already had). */
    boolean deleteToken(String tokenId);
}
