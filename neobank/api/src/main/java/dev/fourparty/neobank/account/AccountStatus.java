package dev.fourparty.neobank.account;

/**
 * ACTIVE: money moves. FROZEN: a bank-side stop on money in and out (no public endpoint). CLOSED:
 * final, only with a zero balance. Changes are guarded updates (ADR 0008).
 */
public enum AccountStatus {
    ACTIVE,
    FROZEN,
    CLOSED
}
