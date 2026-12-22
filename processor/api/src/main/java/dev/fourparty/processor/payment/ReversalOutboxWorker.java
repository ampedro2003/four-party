package dev.fourparty.processor.payment;

import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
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
    /**
     * Reversals sent at once. One at a time, each send plus its commit took about 50 ms, which capped the
     * outbox at 20 a second (PL6b). Few, so the outbox never takes the request path's connections.
     */
    private static final int SENDERS = 4;

    private static final Duration STALE_MARGIN = Duration.ofSeconds(30);

    private final PaymentService service;
    private final PaymentRepository payments;
    private final NetworkClient network;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final Duration timeout;
    private final Duration lease;
    private final ExecutorService senders = Executors.newFixedThreadPool(
            SENDERS, Thread.ofPlatform().name("reversal-sender-", 0).factory());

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
        return pass().delivered();
    }

    /**
     * Passes until one finds less than a full batch. Waiting a second after every batch of 20 capped the
     * outbox at about 15 reversals a second, so under load cancelled holds were released minutes late
     * (PL6b); now it waits only once it has caught up.
     */
    public void drain() {
        while (pass().claimed() == BATCH) {
            // keep going: more are due
        }
    }

    private record Pass(int claimed, int delivered) {}

    @PreDestroy
    void stop() throws InterruptedException {
        senders.shutdown();
        senders.awaitTermination(10, TimeUnit.SECONDS);
    }

    private Pass pass() {
        Instant now = clock.instant();
        List<PaymentRepository.DueReversal> due =
                transactions.execute(status -> payments.claimDue(now, now.plus(lease), BATCH));
        List<Callable<Boolean>> sends = due.stream()
                .map(reversal -> (Callable<Boolean>) () -> deliverOne(reversal))
                .toList();
        int delivered = 0;
        try {
            for (Future<Boolean> sent : senders.invokeAll(sends)) {
                if (Boolean.TRUE.equals(sent.get())) {
                    delivered++;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Pass(0, delivered); // shutting down: the leases bring the rest back later
        } catch (java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException("A reversal send failed unexpectedly", e.getCause());
        }
        return new Pass(due.size(), delivered);
    }

    /** One reversal: send it, then record the outcome in its own transaction. */
    private boolean deliverOne(PaymentRepository.DueReversal reversal) {
        boolean ok = send(reversal);
        Instant after = clock.instant();
        if (ok) {
            transactions.executeWithoutResult(status -> payments.delivered(reversal.id(), after));
        } else {
            Duration backoff = Duration.ofSeconds(Math.min(60, 1L << Math.min(reversal.attempts() - 1, 6)));
            transactions.executeWithoutResult(status -> payments.retryAt(reversal.id(), after.plus(backoff)));
            log.warn(
                    "Reversal of payment {} not accepted (attempt {}); retrying in {}",
                    reversal.paymentId(),
                    reversal.attempts(),
                    backoff);
        }
        return ok;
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
            worker.drain();
        }

        /** Its own schedule, so a slow outbox (network down) never delays the sweep. */
        @Scheduled(fixedDelayString = "${processor.network.outbox-interval}")
        void sweep() {
            worker.sweep();
        }
    }
}
