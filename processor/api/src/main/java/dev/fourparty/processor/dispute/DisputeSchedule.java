package dev.fourparty.processor.dispute;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Reads the network's dispute changes every {@code processor.disputes.poll-interval} (PR7 design). */
@Component
@ConditionalOnProperty(name = "processor.disputes.poll-enabled", havingValue = "true")
class DisputeSchedule {

    private final DisputeService disputes;

    DisputeSchedule(DisputeService disputes) {
        this.disputes = disputes;
    }

    @Scheduled(fixedDelayString = "${processor.disputes.poll-interval}")
    void poll() {
        disputes.poll();
    }
}
