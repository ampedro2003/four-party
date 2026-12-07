package dev.fourparty.network.routing;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** {@code network.routing.*} (ADR 0023). */
@ConfigurationProperties("network.routing")
public record RoutingProperties(Duration issuerTimeout, boolean outboxSchedulerEnabled, Duration outboxInterval) {}
