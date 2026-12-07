package dev.fourparty.neobank.authorization;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** {@code neobank.clearing.*} (N5): how long a card hold waits for clearing before it is released. */
@ConfigurationProperties("neobank.clearing")
public record ClearingProperties(Duration holdExpiry, Duration expiryInterval, boolean expirySchedulerEnabled) {}
