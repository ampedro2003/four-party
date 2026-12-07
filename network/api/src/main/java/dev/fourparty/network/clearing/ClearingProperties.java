package dev.fourparty.network.clearing;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** {@code network.clearing.*}: the issuer clearing outbox worker (C3). */
@ConfigurationProperties(prefix = "network.clearing")
public record ClearingProperties(boolean outboxSchedulerEnabled, Duration outboxInterval) {}
