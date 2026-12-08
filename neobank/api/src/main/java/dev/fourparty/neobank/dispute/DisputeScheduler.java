package dev.fourparty.neobank.dispute;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/** Files waiting disputes every {@code neobank.disputes.poll-interval}; tests switch it off and call it. */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "neobank.disputes.scheduler-enabled", havingValue = "true")
public class DisputeScheduler {

    private final DisputeService disputes;

    public DisputeScheduler(DisputeService disputes) {
        this.disputes = disputes;
    }

    @Scheduled(fixedDelayString = "${neobank.disputes.poll-interval}")
    void run() {
        disputes.fileOnce();
    }
}
