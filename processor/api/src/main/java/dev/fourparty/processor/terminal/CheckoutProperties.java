package dev.fourparty.processor.terminal;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The hosted checkout's mocked 3-D Secure (ADR 0042): online payments from {@code challengeFromMinor}
 * up are challenged, and {@code challengeCode} is the one code the mock "sends" to the cardholder.
 */
@ConfigurationProperties("processor.checkout")
public record CheckoutProperties(long challengeFromMinor, String challengeCode) {

    public CheckoutProperties {
        if (challengeFromMinor < 1) {
            throw new IllegalArgumentException("processor.checkout.challenge-from-minor must be positive");
        }
        if (challengeCode == null || !challengeCode.matches("^[0-9]{6}$")) {
            throw new IllegalArgumentException("processor.checkout.challenge-code must be six digits");
        }
    }

    @Override
    public String toString() {
        return "CheckoutProperties[" + challengeFromMinor + ", code <hidden>]";
    }
}
