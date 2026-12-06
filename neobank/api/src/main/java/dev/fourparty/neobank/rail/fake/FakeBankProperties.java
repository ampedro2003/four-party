package dev.fourparty.neobank.rail.fake;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code neobank.fake-bank.*}: how slow the fake external bank is.
 *
 * @param settleDelay how long an accepted withdrawal stays PENDING before it settles
 * @param returnDelay for IBANs ending in 0001, how long after settling the money comes back
 */
@ConfigurationProperties("neobank.fake-bank")
public record FakeBankProperties(Duration settleDelay, Duration returnDelay) {}
