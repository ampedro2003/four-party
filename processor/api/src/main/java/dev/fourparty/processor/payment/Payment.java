package dev.fourparty.processor.payment;

import java.time.Instant;
import java.util.UUID;

/**
 * A payment as stored (ADR 0025). No card number: its first six and last four digits. Captured
 * amount, clearing and settlement fields come with PR5 (ADR 0031) and are null until they apply.
 */
public record Payment(
        UUID id,
        UUID merchantId,
        String reference,
        long amountMinor,
        String currency,
        String entryMode,
        String cardBin,
        String cardLast4,
        int expMonth,
        int expYear,
        String status,
        String responseCode,
        String authorizationCode,
        String declineReason,
        Instant createdAt,
        Instant updatedAt,
        Long capturedAmountMinor,
        String clearingStatus,
        String clearingId,
        String clearingRejection,
        Instant settledAt,
        /** What refunds that did not fail give back (ADR 0033); zero until there are any. */
        long refundedAmountMinor,
        /** What disputes the merchant hasn't won hold of it (PR7): refunds may take only the rest. */
        long disputedAmountMinor,
        /** Online only (PR8): FRICTIONLESS or CHALLENGED (mocked 3-D Secure); null in person and by API. */
        String authentication) {}
