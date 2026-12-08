package dev.fourparty.neobank.dispute;

import java.time.Instant;
import java.util.UUID;

/** A customer's dispute of a card payment, with what the customer sees of the payment. */
public record CardDispute(
        UUID id,
        UUID userId,
        UUID authorizationId,
        UUID accountId,
        UUID cardId,
        String cardLast4,
        String merchantName,
        String originalMessageId,
        UUID paymentTransactionId,
        long amountMinor,
        String currency,
        String reasonCode,
        String note,
        String status,
        String networkDisputeId,
        String rejectionReason,
        String merchantEvidence,
        String outcome,
        String closedReason,
        Instant respondBy,
        int attempts,
        Instant createdAt,
        Instant updatedAt) {

    /** Before the network has it, or after it refused it. */
    public boolean filed() {
        return networkDisputeId != null;
    }
}
