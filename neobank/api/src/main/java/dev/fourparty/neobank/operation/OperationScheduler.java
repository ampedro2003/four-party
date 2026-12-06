package dev.fourparty.neobank.operation;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Runs {@link OperationWorker} every {@code neobank.operations.poll-interval}. Separate from the worker so
 * tests can switch scheduling off and call it directly. Several instances of the app may each run one:
 * the worker's claim with SKIP LOCKED keeps them off each other's operations.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "neobank.operations.scheduler-enabled", havingValue = "true")
public class OperationScheduler {

    private final OperationWorker worker;

    public OperationScheduler(OperationWorker worker) {
        this.worker = worker;
    }

    /** fixedDelay: the next run starts only after this one finished. */
    @Scheduled(fixedDelayString = "${neobank.operations.poll-interval}")
    void run() {
        worker.runOnce();
    }
}
