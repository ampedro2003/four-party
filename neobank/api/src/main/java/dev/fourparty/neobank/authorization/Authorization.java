package dev.fourparty.neobank.authorization;

import java.time.Instant;
import java.util.UUID;

/** A stored authorization message and the answer it got. */
public record Authorization(
        UUID id,
        String messageId,
        String requestHash,
        UUID cardId,
        UUID accountId,
        long amountMinor,
        String currency,
        String merchantName,
        String responseCode,
        String authorizationCode,
        String status,
        UUID holdTransactionId,
        Instant createdAt,
        /** Set once a clearing record was applied (N5): from the hold, or late after its release. */
        UUID clearingTransactionId) {}
