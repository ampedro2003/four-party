package dev.fourparty.neobank.dispute;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code neobank.disputes.*} (N6; ADR 0036): where the card network's issuer API is, the key it issued
 * us, and the worker that files disputes.
 */
@ConfigurationProperties("neobank.disputes")
public record DisputeProperties(
        String networkUrl, String networkKey, boolean schedulerEnabled, Duration pollInterval, Duration timeout) {

    @Override
    public String toString() {
        return "DisputeProperties[" + networkUrl + ", key <hidden>]";
    }
}
