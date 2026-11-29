package dev.fourparty.neobank.user;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Runs {@link VerificationJob} every {@code neobank.verification.poll-interval}. Kept apart from the job
 * so tests can switch scheduling off ({@code scheduler-enabled: false}) and call the job directly,
 * without timing-dependent waits.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "neobank.verification.scheduler-enabled", havingValue = "true")
public class VerificationScheduler {

    private final VerificationJob job;

    public VerificationScheduler(VerificationJob job) {
        this.job = job;
    }

    /** fixedDelay: the next run starts only after this one finished, so runs never overlap. */
    @Scheduled(fixedDelayString = "${neobank.verification.poll-interval}")
    void run() {
        job.runOnce();
    }
}
