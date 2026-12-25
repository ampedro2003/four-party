package dev.fourparty.network.routing;

import java.time.Instant;

/**
 * An acquirer's authorization request (acquirer.yaml), validated. Holds the card number and maybe the
 * security code only in memory while it is forwarded: {@link #toString()} hides both. The code is never
 * stored, and the number only encrypted for a stand-in advice until the issuer has it (ADR 0045); the
 * network otherwise keeps the BIN prefix and the last four digits.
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
        Instant transmittedAt,
        boolean tokenized) {

    /** The same request with the card number behind the acquirer's network token (PR8, ADR 0042). */
    public AuthorizationRequest detokenized(String realPan, int realExpMonth, int realExpYear) {
        return new AuthorizationRequest(
                messageId,
                stan,
                rrn,
                realPan,
                realExpMonth,
                realExpYear,
                cvv,
                amountMinor,
                currency,
                entryMode,
                merchantName,
                mcc,
                merchantCity,
                merchantCountry,
                transmittedAt,
                true);
    }

    public String last4() {
        return pan.substring(pan.length() - 4);
    }

    @Override
    public String toString() {
        return "AuthorizationRequest[" + messageId + ", " + amountMinor + " " + currency + ", card <hidden>]";
    }
}
