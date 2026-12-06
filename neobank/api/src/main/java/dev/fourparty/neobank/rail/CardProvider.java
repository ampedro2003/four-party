package dev.fourparty.neobank.rail;

import java.util.Optional;

/**
 * A card payment provider, as the neobank sees it (ADR 0015): it turns a card number into a token and
 * charges cards by token. In N2 the only implementation is a fake ({@code rail.fake}).
 *
 * <p>Every method may throw {@link RailTimeoutException}: the outcome is then unknown, and the caller asks
 * again with the same key rather than assume either way.
 */
public interface CardProvider {

    /**
     * Exchanges a card for a token (ADR 0016). The number and CVV go no further than this call. Not
     * idempotent and needs no key: tokenizing again just gives another token for the same card (with the
     * same fingerprint).
     */
    TokenizeResult tokenize(String number, int expMonth, int expYear, String cvv);

    /**
     * Charges a tokenized card. <b>Idempotent on {@code idempotencyKey}</b>: calling again with the same key
     * returns the first call's result and never charges twice. The neobank uses its operation id.
     */
    ChargeResult charge(String idempotencyKey, String token, long amountMinor, String currency);

    /** What happened to the charge made with this key; empty if the provider never received it. */
    Optional<Charge> charge(String idempotencyKey);

    /**
     * Cancels the charge with this key if the provider hasn't taken it. {@code true} when the provider
     * guarantees the card was not and never will be charged under this key (a late {@code charge} with it
     * is refused); {@code false} when it has the charge, which may still succeed. Idempotent. See
     * {@link ExternalBank#cancel} for why giving up needs this rather than a read.
     */
    boolean cancel(String idempotencyKey);

    sealed interface TokenizeResult {
        /** {@code fingerprint}: the same for every token of the same card, so duplicates can be spotted. */
        record Tokenized(String token, String fingerprint, String brand, String last4) implements TokenizeResult {}

        /** The provider won't accept this card (for example the issuer refused verification). */
        record Refused(String reason) implements TokenizeResult {}
    }

    sealed interface ChargeResult {
        /** Taken; approval comes later (see {@link #charge(String)}). */
        record Accepted(String reference) implements ChargeResult {}

        /** Refused at once; the card was not charged. */
        record Declined(String failureCode) implements ChargeResult {}
    }

    enum ChargeState {
        PENDING,
        APPROVED,
        DECLINED
    }

    record Charge(String reference, ChargeState state, String failureCode) {}
}
