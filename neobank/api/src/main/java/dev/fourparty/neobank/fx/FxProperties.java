package dev.fourparty.neobank.fx;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Exchanges between a user's accounts (N7, ADR 0040).
 *
 * @param midRates units of each currency per euro, the centre of the mocked market; the supported
 *     currencies are exactly these keys (EUR is 1)
 * @param wobble how far the mocked rates drift either side of {@code midRates}, as a fraction (0.003)
 * @param spreadBps what the customer's rate gives up against the mid, in basis points
 * @param quoteTtl how long a quote can be exchanged
 * @param maxSellEur the most one exchange may sell, in euros at the mid
 */
@ConfigurationProperties("neobank.fx")
public record FxProperties(
        Map<String, BigDecimal> midRates, BigDecimal wobble, int spreadBps, Duration quoteTtl, BigDecimal maxSellEur) {}
