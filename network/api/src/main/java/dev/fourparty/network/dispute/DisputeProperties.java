package dev.fourparty.network.dispute;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** {@code network.disputes.*}: how long each side has to answer, and the workers (ADR 0036). */
@ConfigurationProperties(prefix = "network.disputes")
public record DisputeProperties(
        int acquirerDays,
        int issuerDays,
        boolean schedulerEnabled,
        Duration outboxInterval,
        Duration deadlineInterval) {}
