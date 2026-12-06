package dev.fourparty.neobank.authorization;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code neobank.network.*} (ADR 0021).
 *
 * @param inboundKey the bearer key the card network sends on {@code /network/**}
 */
@ConfigurationProperties("neobank.network")
public record NetworkProperties(String inboundKey) {

    public NetworkProperties {
        if (inboundKey == null || inboundKey.length() < 16) {
            throw new IllegalArgumentException("neobank.network.inbound-key must be at least 16 characters");
        }
    }
}
