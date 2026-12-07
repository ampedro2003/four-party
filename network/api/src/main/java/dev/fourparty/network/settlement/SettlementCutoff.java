package dev.fourparty.network.settlement;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * The daily cut-off (ADR 0029): closes the cycle at {@code network.settlement.cutoff-cron} (UTC;
 * {@code "-"} turns it off). Its idempotency key is the date, so several network instances close the
 * day's cycle once. A cut-off missed while the network was down is not made up: its records simply
 * go into the next close (C4 review).
 */
@Component
public class SettlementCutoff {

    private final SettlementService settlement;
    private final Clock clock;

    public SettlementCutoff(SettlementService settlement, Clock clock) {
        this.settlement = settlement;
        this.clock = clock;
    }

    @Scheduled(cron = "${network.settlement.cutoff-cron}", zone = "UTC")
    void run() { // package-private: SettlementTest runs it directly
        settlement.close("cutoff-" + LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC));
    }
}
