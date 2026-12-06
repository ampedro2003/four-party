package dev.fourparty.network.security;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** {@code network.operator.*}: the operator API's bearer key (C1 design). */
@ConfigurationProperties("network.operator")
public record OperatorProperties(String key) {

    public OperatorProperties {
        if (key == null || key.length() < 16) {
            throw new IllegalArgumentException("network.operator.key must be at least 16 characters");
        }
    }
}
