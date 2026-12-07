package dev.fourparty.processor.security;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** {@code processor.operator.*}: the admin API's bearer key (PR1 design). */
@ConfigurationProperties("processor.operator")
public record OperatorProperties(String key) {

    public OperatorProperties {
        if (key == null || key.length() < 16) {
            throw new IllegalArgumentException("processor.operator.key must be at least 16 characters");
        }
    }

    @Override
    public String toString() {
        return "OperatorProperties[key <hidden>]";
    }
}
