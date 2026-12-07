package dev.fourparty.processor.settlement;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Reads new settlement reports every {@code processor.settlement.poll-interval} (ADR 0031). */
@Component
@ConditionalOnProperty(name = "processor.settlement.poll-enabled", havingValue = "true")
class SettlementSchedule {

    private final SettlementService settlement;

    SettlementSchedule(SettlementService settlement) {
        this.settlement = settlement;
    }

    @Scheduled(fixedDelayString = "${processor.settlement.poll-interval}")
    void poll() {
        settlement.poll();
    }
}
