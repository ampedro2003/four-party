package dev.fourparty.neobank.user;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code neobank.verification.*}: the mocked identity check.
 *
 * @param delay how long a new user waits in PENDING_VERIFICATION before a decision (a few seconds, so
 *     the app can show a "verifying" state)
 * @param pollInterval how often the job looks for users to decide
 * @param batchSize at most this many users per run
 * @param schedulerEnabled false in tests, which call the job directly
 */
@ConfigurationProperties("neobank.verification")
public record VerificationProperties(Duration delay, Duration pollInterval, int batchSize, boolean schedulerEnabled) {}
