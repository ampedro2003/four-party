package dev.fourparty.processor.terminal;

import java.time.Instant;
import java.util.UUID;

/** A hosted terminal session (ADR 0026). */
public record TerminalSession(
        UUID id,
        UUID merchantId,
        long amountMinor,
        String currency,
        String reference,
        String returnUrl,
        String status,
        int attempts,
        String payingKey,
        UUID paymentId,
        Instant createdAt,
        Instant expiresAt,
        Instant updatedAt) {}
