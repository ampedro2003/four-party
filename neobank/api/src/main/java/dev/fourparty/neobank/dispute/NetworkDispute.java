package dev.fourparty.neobank.dispute;

import java.time.Instant;

/**
 * A dispute as the card network says it is now (issuer-api.yaml {@code Dispute}): what we apply, whether
 * it came as an answer to our call or pushed as an update.
 */
public record NetworkDispute(
        String networkId,
        String issuerDisputeId,
        String status,
        String evidence,
        String outcome,
        String closedReason,
        Instant respondBy,
        Instant updatedAt) {}
