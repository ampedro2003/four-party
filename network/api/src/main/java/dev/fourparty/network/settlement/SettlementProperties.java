package dev.fourparty.network.settlement;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code network.settlement.*} (ADR 0029): fee rates in basis points, the issuer report outbox, and the
 * daily cut-off ({@code "-"} turns it off).
 */
@ConfigurationProperties(prefix = "network.settlement")
public record SettlementProperties(
        int interchangeBps,
        int acquirerFeeBps,
        int issuerFeeBps,
        boolean outboxSchedulerEnabled,
        Duration outboxInterval,
        String cutoffCron) {}
