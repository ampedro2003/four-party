package dev.fourparty.neobank.rail;

/**
 * An outside party didn't answer in time. The request may or may not have been carried out: retry with
 * the same idempotency key to find out, never assume it failed.
 */
public class RailTimeoutException extends RuntimeException {

    public RailTimeoutException(String message) {
        super(message);
    }
}
