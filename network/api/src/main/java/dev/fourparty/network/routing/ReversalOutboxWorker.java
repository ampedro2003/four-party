package dev.fourparty.network.routing;

import dev.fourparty.network.registry.RegistryService;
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
 * Delivers queued reversals to issuers until each is acknowledged (ADR 0023). Claim (a short
 * transaction with a lease), send (no transaction), then mark delivered or schedule a retry with
 * backoff: 1 s, 2 s, 4 s ... up to a minute.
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
    /** How long past the issuer timeout an authorization may stay PENDING before the sweeper acts. */
    private static final Duration STALE_MARGIN = Duration.ofSeconds(30);

    private final RoutingRepository routing;
    private final RegistryService registry;
    private final IssuerClient issuers;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final RoutingService service;
    private final Duration issuerTimeout;
    private final Duration lease;
    private final ExecutorService senders = Executors.newFixedThreadPool(
            SENDERS, Thread.ofPlatform().name("reversal-sender-", 0).factory());

    public ReversalOutboxWorker(
            RoutingService service,
            RoutingProperties properties,
            RoutingRepository routing,
            RegistryService registry,
            IssuerClient issuers,
            PlatformTransactionManager transactionManager,
            Clock clock) {
        this.routing = routing;
        this.registry = registry;
        this.issuers = issuers;
        this.transactions = new TransactionTemplate(transactionManager);
        this.clock = clock;
        this.service = service;
        this.issuerTimeout = properties.issuerTimeout();
        // Longer than a whole batch can take, so no claim lapses while it is still being sent.
        this.lease = properties.issuerTimeout().multipliedBy(BATCH).plusSeconds(30);
    }

    /**
     * One pass: first times out authorizations nobody concluded (queuing their reversals), then sends
     * every due reversal once. Returns how many were delivered.
     */
    public int runOnce() {
        service.sweepStalePending(issuerTimeout.plus(STALE_MARGIN), BATCH);
        return pass().delivered();
    }

    /**
     * One pass, then more while each finds a full batch. Waiting a second after every batch of 20 capped
     * the outbox at about 15 reversals a second, so under load holds were released minutes late (PL6b);
     * now it waits only once it has caught up.
     */
    public void drain() {
        service.sweepStalePending(issuerTimeout.plus(STALE_MARGIN), BATCH);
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
        List<RoutingRepository.DueReversal> due =
                transactions.execute(status -> routing.claimDue(now, now.plus(lease), BATCH));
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
    private boolean deliverOne(RoutingRepository.DueReversal reversal) {
        boolean ok = send(reversal);
        Instant after = clock.instant();
        if (ok) {
            transactions.executeWithoutResult(status -> routing.delivered(reversal, after));
        } else {
            Duration backoff = Duration.ofSeconds(Math.min(60, 1L << Math.min(reversal.attempts() - 1, 6)));
            transactions.executeWithoutResult(status -> routing.retryAt(reversal, after.plus(backoff)));
            log.warn(
                    "Reversal {} not delivered to {} (attempt {}); retrying in {}",
                    reversal.id(),
                    reversal.issuerCode(),
                    reversal.attempts(),
                    backoff);
        }
        return ok;
    }

    /** One reversal; any failure (unknown issuer, bad key, network) just means "retry later". */
    private boolean send(RoutingRepository.DueReversal reversal) {
        try {
            RegistryService.IssuerConnection issuer = registry.connection(reversal.issuerCode());
            return issuers.reverse(
                    issuer,
                    "nwr-" + reversal.id(),
                    RoutingService.issuerMessageId(reversal.authorizationId()),
                    reversal.reason());
        } catch (RuntimeException e) {
            log.error("Reversal {} could not be sent", reversal.id(), e);
            return false;
        }
    }

    @Component
    @ConditionalOnProperty(name = "network.routing.outbox-scheduler-enabled", havingValue = "true")
    static class Schedule {
        private final ReversalOutboxWorker worker;

        Schedule(ReversalOutboxWorker worker) {
            this.worker = worker;
        }

        @Scheduled(fixedDelayString = "${network.routing.outbox-interval}")
        void run() {
            worker.drain();
        }
    }
}
