package dev.fourparty.neobank.rail.fake;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code neobank.fake-card.*}: the fake card provider.
 *
 * @param approveDelay how long an accepted charge stays PENDING before it is approved (or, for a card
 *     ending 9995, declined)
 * @param fingerprintSecret the provider's own key for card fingerprints (an HMAC of the number), so a
 *     fingerprint can't be turned back into a number by trying every possible one
 */
@ConfigurationProperties("neobank.fake-card")
public record FakeCardProperties(Duration approveDelay, String fingerprintSecret) {}
