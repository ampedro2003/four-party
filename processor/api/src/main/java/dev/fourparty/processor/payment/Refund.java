package dev.fourparty.processor.payment;

import java.time.Instant;
import java.util.UUID;

/** A refund as stored (V5; ADR 0033). */
public record Refund(
        UUID id,
        UUID merchantId,
        UUID paymentId,
        long amountMinor,
        String currency,
        String reason,
        String status,
        String clearingStatus,
        String clearingId,
        String failureReason,
        Instant createdAt,
        Instant updatedAt,
        Instant settledAt) {}
