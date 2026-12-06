package dev.fourparty.neobank.ledger;

/**
 * How a posting may change a <b>customer</b> account's cached balance (ADR 0010). Internal accounts have
 * no cached balance, so for them the rule only has to match the sign.
 */
public enum PostingRule {
    /** Money in. Needs an ACTIVE account. */
    CREDIT,
    /**
     * Money in that the bank owes the customer whatever state their account is in: a refund of a
     * withdrawal the external bank refused, or a returned withdrawal. Allowed on ACTIVE or FROZEN
     * accounts (a freeze stops money leaving, not money coming back); refused only on CLOSED ones,
     * which closing prevents while such money can still arrive.
     */
    FORCED_CREDIT,
    /**
     * Money out that the customer asked for (transfer, withdrawal, card authorization): needs an ACTIVE
     * account and enough balance, checked atomically in the UPDATE. Zero rows = insufficient funds.
     */
    VOLUNTARY_DEBIT,
    /**
     * Money out the bank must post anyway (late clearing, chargeback, fee): may take the balance
     * negative, an overdraft the bank must recover. Allowed on ACTIVE or FROZEN accounts.
     */
    FORCED_DEBIT
}
