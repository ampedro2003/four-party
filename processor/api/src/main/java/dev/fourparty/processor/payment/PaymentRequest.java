package dev.fourparty.processor.payment;

/** What a merchant asks to authorize, validated. Holds the card number in memory only. */
public record PaymentRequest(
        long amountMinor,
        String currency,
        String cardNumber,
        int expMonth,
        int expYear,
        String cvv,
        String entryMode,
        String reference,
        /** How the hosted checkout authenticated the cardholder (ADR 0042); null otherwise. */
        String authentication,
        /** Whether the checkout's attempt asked to save the card: part of the attempt (ADR 0042). */
        boolean saveCard) {

    @Override
    public String toString() {
        return "PaymentRequest[" + amountMinor + " " + currency + ", card ••"
                + cardNumber.substring(cardNumber.length() - 4) + ", " + entryMode + "]";
    }
}
