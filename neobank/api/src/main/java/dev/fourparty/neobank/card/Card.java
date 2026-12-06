package dev.fourparty.neobank.card;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** An issued card as stored, minus its secrets: the number stays encrypted in the row (ADR 0018). */
public record Card(
        UUID id,
        UUID userId,
        UUID accountId,
        String last4,
        int expMonth,
        int expYear,
        String name,
        String status,
        long perPaymentLimitMinor,
        long dailyLimitMinor,
        List<MerchantCategory> blockedCategories,
        Instant createdAt,
        Instant updatedAt,
        String currency) {}
