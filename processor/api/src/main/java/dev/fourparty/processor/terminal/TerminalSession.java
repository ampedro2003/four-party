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
        Instant updatedAt,
        /** IN_PERSON (the virtual terminal) or ONLINE (the hosted checkout, ADR 0042). */
        String channel,
        /** The merchant's customer, online only: whose saved cards the checkout offers. */
        String customerRef) {

    public boolean online() {
        return channel.equals("ONLINE");
    }
}
