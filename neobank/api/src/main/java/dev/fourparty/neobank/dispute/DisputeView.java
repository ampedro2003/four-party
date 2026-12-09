package dev.fourparty.neobank.dispute;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.fourparty.neobank.web.ApiTime;
import dev.fourparty.neobank.web.PublicId;

/**
 * A dispute as the customer sees it (openapi.yaml {@code Dispute}). {@code outcome} is from the
 * customer's side: WON or LOST.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record DisputeView(
        String id,
        String transactionId,
        String cardId,
        String last4,
        String merchantName,
        Money amount,
        String reasonCode,
        String note,
        String status,
        String rejectionReason,
        String merchantEvidence,
        String outcome,
        String closedReason,
        String respondBy,
        String createdAt,
        String updatedAt) {

    public record Money(long amountMinor, String currency) {}

    static DisputeView from(CardDispute d) {
        return new DisputeView(
                PublicId.encode(PublicId.DISPUTE, d.id()),
                PublicId.encode(PublicId.TRANSACTION, d.paymentTransactionId()),
                PublicId.encode(PublicId.ISSUED_CARD, d.cardId()),
                d.cardLast4(),
                d.merchantName(),
                new Money(d.amountMinor(), d.currency()),
                d.reasonCode(),
                d.note(),
                d.status(),
                d.rejectionReason(),
                d.merchantEvidence(),
                d.outcome() == null ? null : d.outcome().equals("ISSUER_WON") ? "WON" : "LOST",
                d.closedReason(),
                // Only the customer's own deadline: answering a merchant's evidence.
                d.status().equals("REPRESENTED") && d.respondBy() != null ? ApiTime.format(d.respondBy()) : null,
                ApiTime.format(d.createdAt()),
                ApiTime.format(d.updatedAt()));
    }
}
