package dev.fourparty.processor.terminal;

import java.time.Instant;
import java.util.UUID;

/**
 * A customer's card saved by the online checkout (ADR 0042): only the network's token, its last four
 * digits and expiry. The token pays only through this processor, and only from this merchant's
 * checkout for this customer.
 */
public record SavedCard(
        UUID id,
        UUID merchantId,
        String customerRef,
        String networkTokenId,
        String token,
        String last4,
        int expMonth,
        int expYear,
        String status,
        Instant createdAt) {

    @Override
    public String toString() {
        return "SavedCard[" + id + ", ••" + last4 + ", " + status + "]";
    }
}
