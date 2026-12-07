package dev.fourparty.processor.payment;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Delivers queued reversals to the network until each is accepted (ADR 0025), after sweeping payments
 * left RECEIVED. Claim with a lease, send outside any transaction, then mark delivered or back off:
 * 1 s, 2 s, 4 s ... up to a minute.
 */
@Component
public class ReversalOutboxWorker {

    private static final Logger log = LoggerFactory.getLogger(ReversalOutboxWorker.class);
    private static final int BATCH = 20;
    private static final Duration STALE_MARGIN = Duration.ofSeconds(30);

    private final PaymentService service;
    private final PaymentRepository payments;
    private final NetworkClient network;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final Duration timeout;
    private final Duration lease;

    ReversalOutboxWorker(
            PaymentService service,
            PaymentRepository payments,
            NetworkClient network,
            NetworkProperties properties,
            PlatformTransactionManager transactionManager,
            Clock clock) {
        this.service = service;
        this.payments = payments;
        this.network = network;
        this.transactions = new TransactionTemplate(transactionManager);
        this.clock = clock;
        this.timeout = properties.timeout();
        // Longer than a whole batch can take, so no claim lapses while it is still being sent.
        this.lease = properties.timeout().multipliedBy(BATCH).plusSeconds(30);
    }

    /** One pass of both jobs, for tests and tools. Returns how many reversals were delivered. */
    public int runOnce() {
        sweep();
        return deliver();
    }

    /** Fails payments left RECEIVED (the processor stopped mid-call) and queues their reversals. */
    public int sweep() {
        return service.sweepStaleReceived(timeout.plus(STALE_MARGIN), BATCH);
    }

    /** Sends every due reversal once. Returns how many were delivered. */
    public int deliver() {
        Instant now = clock.instant();
        List<PaymentRepository.DueReversal> due =
                transactions.execute(status -> payments.claimDue(now, now.plus(lease), BATCH));
        int delivered = 0;
        for (PaymentRepository.DueReversal reversal : due) {
            boolean ok = send(reversal);
            Instant after = clock.instant();
            if (ok) {
                transactions.executeWithoutResult(status -> payments.delivered(reversal.id(), after));
                delivered++;
            } else {
                Duration backoff = Duration.ofSeconds(Math.min(60, 1L << Math.min(reversal.attempts() - 1, 6)));
                transactions.executeWithoutResult(status -> payments.retryAt(reversal.id(), after.plus(backoff)));
                log.warn(
                        "Reversal of payment {} not accepted (attempt {}); retrying in {}",
                        reversal.paymentId(),
                        reversal.attempts(),
                        backoff);
            }
        }
        return delivered;
    }

    private boolean send(PaymentRepository.DueReversal reversal) {
        try {
            return network.reverse(
                    "rev-" + reversal.id(), PaymentService.messageId(reversal.paymentId()), reversal.reason());
        } catch (RuntimeException e) {
            log.error("Reversal {} could not be sent", reversal.id(), e);
            return false;
        }
    }

    @Component
    @ConditionalOnProperty(name = "processor.network.outbox-scheduler-enabled", havingValue = "true")
    static class Schedule {
        private final ReversalOutboxWorker worker;

        Schedule(ReversalOutboxWorker worker) {
            this.worker = worker;
        }

        @Scheduled(fixedDelayString = "${processor.network.outbox-interval}")
        void deliver() {
            worker.deliver();
        }

        /** Its own schedule, so a slow outbox (network down) never delays the sweep. */
        @Scheduled(fixedDelayString = "${processor.network.outbox-interval}")
        void sweep() {
            worker.sweep();
        }
    }
}
