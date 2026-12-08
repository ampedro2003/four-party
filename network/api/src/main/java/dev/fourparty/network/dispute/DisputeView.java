package dev.fourparty.network.dispute;

import dev.fourparty.network.web.ApiTime;
import dev.fourparty.network.web.PublicId;
import java.time.Instant;

/**
 * A dispute as one member sees it (ADR 0036). The issuer sees its own {@code issuerDisputeId} and the
 * message id the network gave it ({@code nw-…}); the acquirer sees its own message id and the change
 * {@code sequence} it polls by; the operator sees both. Absent fields are omitted.
 */
public record DisputeView(
        String id,
        String issuerDisputeId,
        String issuerId,
        String acquirerId,
        String originalMessageId,
        Money amount,
        String reasonCode,
        String note,
        String status,
        String evidence,
        String outcome,
        String closedReason,
        String respondBy,
        Long sequence,
        String createdAt,
        String updatedAt,
        String representedAt,
        String closedAt) {

    public record Money(long amountMinor, String currency) {}

    static DisputeView forIssuer(Dispute d) {
        return of(d, d.issuerDisputeId(), null, null, "nw-" + d.authorizationId(), null);
    }

    static DisputeView forAcquirer(Dispute d) {
        return of(d, null, d.issuerCode(), null, d.acquirerMessageId(), d.changeSeq());
    }

    static DisputeView forOperator(Dispute d) {
        return of(d, d.issuerDisputeId(), d.issuerCode(), d.acquirerCode(), d.acquirerMessageId(), d.changeSeq());
    }

    private static DisputeView of(
            Dispute d, String issuerDisputeId, String issuer, String acquirer, String messageId, Long sequence) {
        return new DisputeView(
                PublicId.encode(PublicId.DISPUTE, d.id()),
                issuerDisputeId,
                issuer,
                acquirer,
                messageId,
                new Money(d.amountMinor(), d.currency()),
                d.reasonCode(),
                d.note(),
                d.status(),
                d.evidence(),
                d.outcome(),
                d.closedReason(),
                time(d.deadline()),
                sequence,
                time(d.createdAt()),
                time(d.updatedAt()),
                time(d.representedAt()),
                time(d.closedAt()));
    }

    private static String time(Instant t) {
        return t == null ? null : ApiTime.format(t);
    }
}
