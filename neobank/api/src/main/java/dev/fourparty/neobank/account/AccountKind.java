package dev.fourparty.neobank.account;

/** Who owns an account: a user, or the bank itself (for example FUNDING_EUR, ADR 0009). */
public enum AccountKind {
    CUSTOMER,
    INTERNAL
}
