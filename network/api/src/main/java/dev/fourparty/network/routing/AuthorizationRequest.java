package dev.fourparty.network.routing;

import java.time.Instant;

/**
 * An acquirer's authorization request (acquirer.yaml), validated. Holds the card number and maybe the
 * security code only in memory while it is forwarded: {@link #toString()} hides both, and neither is
 * ever stored (the network keeps the BIN prefix and the last four digits).
 */
public record AuthorizationRequest(
        String messageId,
        String stan,
        String rrn,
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
        Instant transmittedAt) {

    public String last4() {
        return pan.substring(pan.length() - 4);
    }

    @Override
    public String toString() {
        return "AuthorizationRequest[" + messageId + ", " + amountMinor + " " + currency + ", card <hidden>]";
    }
}
