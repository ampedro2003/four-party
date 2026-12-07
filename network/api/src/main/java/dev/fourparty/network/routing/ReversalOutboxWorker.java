package dev.fourparty.network.routing;

import dev.fourparty.network.registry.RegistryService;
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
 * Delivers queued reversals to issuers until each is acknowledged (ADR 0023). Claim (a short
 * transaction with a lease), send (no transaction), then mark delivered or schedule a retry with
 * backoff: 1 s, 2 s, 4 s ... up to a minute.
 */
@Component
public class ReversalOutboxWorker {

    private static final Logger log = LoggerFactory.getLogger(ReversalOutboxWorker.class);
    private static final int BATCH = 20;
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
        Instant now = clock.instant();
        List<RoutingRepository.DueReversal> due =
                transactions.execute(status -> routing.claimDue(now, now.plus(lease), BATCH));
        int delivered = 0;
        for (RoutingRepository.DueReversal reversal : due) {
            boolean ok = send(reversal);
            Instant after = clock.instant();
            if (ok) {
                transactions.executeWithoutResult(status -> routing.delivered(reversal.id(), after));
                delivered++;
            } else {
                Duration backoff = Duration.ofSeconds(Math.min(60, 1L << Math.min(reversal.attempts() - 1, 6)));
                transactions.executeWithoutResult(status -> routing.retryAt(reversal.id(), after.plus(backoff)));
                log.warn(
                        "Reversal {} not delivered to {} (attempt {}); retrying in {}",
                        reversal.id(),
                        reversal.issuerCode(),
                        reversal.attempts(),
                        backoff);
            }
        }
        return delivered;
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
            worker.runOnce();
        }
    }
}
