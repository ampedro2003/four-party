package dev.fourparty.processor.dispute;

import java.time.Instant;
import java.util.UUID;

/**
 * A card network dispute of a merchant's payment, as the network last told us (ADR 0036, PR7 design).
 * {@code outcome} is the network's: ISSUER_WON, or ACQUIRER_WON when the merchant won.
 */
public record Dispute(
        UUID id,
        String networkDisputeId,
        UUID merchantId,
        UUID paymentId,
        long amountMinor,
        String currency,
        String reasonCode,
        String note,
        String status,
        String evidence,
        String outcome,
        String closedReason,
        Instant respondBy,
        long sequence,
        Instant openedAt,
        Instant updatedAt) {

    /** The amount stays held from refunds unless the merchant won (acquirer.yaml, refunds). */
    static boolean holds(String outcome) {
        return !"ACQUIRER_WON".equals(outcome);
    }
}
