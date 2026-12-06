package dev.fourparty.neobank.rail;

import java.util.List;
import java.util.Optional;

/**
 * An external bank, as the neobank sees it (ADR 0015): where withdrawals go and incoming transfers come
 * from. In N2 the only implementation is a fake ({@code rail.fake}); a real one would be an HTTP client.
 *
 * <p>Every method may throw {@link RailTimeoutException}: the call's outcome is then unknown, and the
 * caller must ask again with the same key rather than assume either way.
 */
public interface ExternalBank {

    /**
     * Sends money to an account at another bank. <b>Idempotent on {@code idempotencyKey}</b>: calling
     * again with the same key returns the first call's result and never sends twice. The neobank uses
     * its operation id as the key (ADR 0014).
     */
    SendResult send(String idempotencyKey, String iban, String name, long amountMinor, String currency);

    /** What happened to a transfer sent with this key; empty if the bank never received it. */
    Optional<OutgoingTransfer> outgoing(String idempotencyKey);

    /**
     * Cancels the transfer with this key, if the bank hasn't taken it. Returns {@code true} when the bank
     * guarantees nothing was or will ever be sent under this key: it never had it (and now refuses a late
     * {@code send} with it), or it had already rejected it. Returns {@code false} when the bank has the
     * transfer and it may move money; then the caller must keep following it. Idempotent.
     *
     * <p>This is how a sender gives up safely: "no record right now" is only a point-in-time read, and a
     * slow {@code send} could still land after it (ADR 0014).
     */
    boolean cancel(String idempotencyKey);

    /** Transfers from outside to the neobank's IBANs, not yet acknowledged, oldest first. */
    List<IncomingTransfer> incoming(int limit);

    /** Tells the bank what we did with an incoming transfer: credited it, or sent it back. Idempotent. */
    void acknowledgeIncoming(String reference, boolean credited);

    sealed interface SendResult {
        /** The bank took it; the outcome comes later (see {@link #outgoing}). */
        record Accepted(String reference) implements SendResult {}

        /** Refused at once, for example an account that doesn't exist. Nothing was sent. */
        record Rejected(String failureCode) implements SendResult {}
    }

    enum OutgoingState {
        /** Accepted, not yet settled. */
        PENDING,
        /** The money arrived. Can still be RETURNED later. */
        SETTLED,
        /** Refused; nothing was sent. */
        REJECTED,
        /** Settled, then sent back by the receiving bank (for example the account was closed). */
        RETURNED
    }

    record OutgoingTransfer(String reference, OutgoingState state, String failureCode) {}

    record IncomingTransfer(String reference, String iban, String senderName, long amountMinor, String currency) {}
}
