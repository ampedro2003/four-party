package dev.fourparty.processor.clearing;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * The daily clearing run (ADR 0031), and the resend of a batch left without an answer. By default at 21:00 UTC, an hour before the network's settlement
 * cut-off (ADR 0029), so the day's payments settle the same day.
 */
@Component
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
        name = "processor.clearing.scheduler-enabled",
        havingValue = "true")
class ClearingSchedule {

    private final ClearingService clearing;

    ClearingSchedule(ClearingService clearing) {
        this.clearing = clearing;
    }

    @Scheduled(cron = "${processor.clearing.cron}", zone = "UTC")
    void run() {
        clearing.run();
    }

    /**
     * A batch whose answer was lost is sent again soon, not tomorrow, so its payments learn their
     * clearing ids before the network settles them (money review of PR5). Only the open run.
     */
    @Scheduled(fixedDelayString = "${processor.clearing.retry-interval}")
    void resendOpen() {
        clearing.run(1, false);
    }
}
