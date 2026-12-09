package dev.fourparty.processor.webhook;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code processor.webhooks.*} (ADR 0034): how deliveries are sent and retried. A failed delivery is
 * tried again after {@code initialBackoff}, doubling up to {@code maxBackoff}, until {@code maxAttempts}.
 */
@ConfigurationProperties("processor.webhooks")
public record WebhookProperties(
        boolean deliveryEnabled,
        Duration pollInterval,
        Duration timeout,
        int maxAttempts,
        Duration initialBackoff,
        Duration maxBackoff) {}
