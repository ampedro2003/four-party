package dev.fourparty.neobank.rail;

/**
 * Demo and test only: makes the external bank "send" money to an IBAN, as a person at another bank
 * would. Implemented by the fake bank; a real bank has no such thing.
 */
public interface SandboxBank {

    /**
     * Queues a transfer from outside to {@code iban}. Idempotent on {@code idempotencyKey}: the same key
     * returns the first transfer's reference. Returns the bank's reference for it.
     */
    String simulateIncoming(String idempotencyKey, String iban, String senderName, long amountMinor, String currency);
}
