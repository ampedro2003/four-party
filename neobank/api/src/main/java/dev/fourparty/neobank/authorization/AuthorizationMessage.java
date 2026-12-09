package dev.fourparty.neobank.authorization;

import java.time.Instant;

/**
 * An authorization request from the network, validated (contracts/network/v1/issuer.yaml). Holds the
 * card number and maybe the security code: {@link #toString()} hides both, so neither reaches a log.
 */
public record AuthorizationMessage(
        String messageId,
        String stan,
        String rrn,
        String acquirerId,
        String pan,
        int expMonth,
        int expYear,
        String cvv,
        long amountMinor,
        String currency,
        String entryMode,
        String merchantName,
        String mcc,
        String merchantCity,
        String merchantCountry,
        Instant transmittedAt,
        boolean tokenized) {

    public boolean cardNotPresent() {
        return entryMode.equals("ECOMMERCE");
    }

    @Override
    public String toString() {
        return "AuthorizationMessage[" + messageId + ", " + amountMinor + " " + currency + " at " + merchantName
                + ", card <hidden>]";
    }
}
