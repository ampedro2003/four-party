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
        String reference) {

    @Override
    public String toString() {
        return "PaymentRequest[" + amountMinor + " " + currency + ", card ••"
                + cardNumber.substring(cardNumber.length() - 4) + ", " + entryMode + "]";
    }
}
