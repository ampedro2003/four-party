package dev.fourparty.neobank.ledger;

import java.util.UUID;

/**
 * One line of a ledger transaction before it is written: an account, a signed amount in minor units
 * (positive increases the account's balance, ADR 0009), its currency, and the rule for the balance.
 */
public record Posting(UUID accountId, long amountMinor, String currency, PostingRule rule) {

    public Posting {
        if (amountMinor == 0) {
            throw new IllegalArgumentException("A posting amount is never zero");
        }
        boolean positive = amountMinor > 0;
        boolean creditRule = rule == PostingRule.CREDIT || rule == PostingRule.FORCED_CREDIT;
        if (positive != creditRule) {
            throw new IllegalArgumentException("Credits are positive and debits negative: " + rule + " " + amountMinor);
        }
    }

    /** The factories take a positive amount and apply the sign, so callers never negate by hand. */
    public static Posting credit(UUID accountId, long amountMinor, String currency) {
        return new Posting(accountId, positive(amountMinor), currency, PostingRule.CREDIT);
    }

    public static Posting forcedCredit(UUID accountId, long amountMinor, String currency) {
        return new Posting(accountId, positive(amountMinor), currency, PostingRule.FORCED_CREDIT);
    }

    public static Posting voluntaryDebit(UUID accountId, long amountMinor, String currency) {
        return new Posting(accountId, -positive(amountMinor), currency, PostingRule.VOLUNTARY_DEBIT);
    }

    public static Posting forcedDebit(UUID accountId, long amountMinor, String currency) {
        return new Posting(accountId, -positive(amountMinor), currency, PostingRule.FORCED_DEBIT);
    }

    /** Positive, so negating it can't overflow (-Long.MIN_VALUE is Long.MIN_VALUE again). */
    private static long positive(long amountMinor) {
        if (amountMinor <= 0) {
            throw new IllegalArgumentException("Pass a positive amount; the factory applies the sign");
        }
        return amountMinor;
    }
}
