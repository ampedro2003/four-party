package dev.fourparty.network.dispute;

import java.time.Instant;
import java.util.UUID;

/** A dispute as the network keeps it (ADR 0036). */
public record Dispute(
        UUID id,
        UUID authorizationId,
        UUID issuerId,
        String issuerCode,
        UUID acquirerId,
        String acquirerCode,
        String acquirerMessageId,
        String issuerDisputeId,
        String requestHash,
        long amountMinor,
        String currency,
        String reasonCode,
        String note,
        String status,
        String evidence,
        String outcome,
        String closedReason,
        Instant respondBy,
        long changeSeq,
        Instant createdAt,
        Instant updatedAt,
        Instant representedAt,
        Instant closedAt) {

    /** Whoever must answer, and by when; nobody once it is in arbitration or closed. */
    public Instant deadline() {
        return status.equals("OPEN") || status.equals("REPRESENTED") ? respondBy : null;
    }
}
