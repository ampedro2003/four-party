package dev.fourparty.network.dispute;

import dev.fourparty.network.registry.RegistryService;
import dev.fourparty.network.routing.IssuerClient;
import dev.fourparty.network.web.PublicId;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The dispute workers (ADR 0036): the outbox that pushes representments and closures to issuers
 * ({@code POST /v1/dispute-updates}), with the lease-and-fence pattern of the other outboxes, and the
 * sweeper that closes disputes whose deadline passed.
 */
@Component
public class DisputeWorkers {

    private static final Logger log = LoggerFactory.getLogger(DisputeWorkers.class);
    private static final int BATCH = 10;
    private static final int ALERT_AFTER = 10;
    private static final Duration LEASE = Duration.ofSeconds(10L * BATCH + 30);

    private final DisputeRepository disputes;
    private final DisputeService service;
    private final RegistryService registry;
    private final IssuerClient issuers;
    private final TransactionTemplate transactions;
    private final Clock clock;

    DisputeWorkers(
            DisputeRepository disputes,
            DisputeService service,
            RegistryService registry,
            IssuerClient issuers,
            PlatformTransactionManager transactionManager,
            Clock clock) {
        this.disputes = disputes;
        this.service = service;
        this.registry = registry;
        this.issuers = issuers;
        this.transactions = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    /** One pass of the outbox: sends every due update once. Returns how many were delivered. */
    public int deliverOnce() {
        Instant now = clock.instant();
        List<DisputeRepository.DueNotification> due =
                transactions.execute(status -> disputes.claimDue(now, now.plus(LEASE), BATCH));
        int delivered = 0;
        for (DisputeRepository.DueNotification n : due) {
            Instant after = clock.instant();
            if (send(n)) {
                transactions.executeWithoutResult(status -> disputes.delivered(n, clock.instant()));
                delivered++;
            } else {
                Duration backoff = Duration.ofSeconds(Math.min(60, 1L << Math.min(n.attempts() - 1, 6)));
                transactions.executeWithoutResult(status -> disputes.retryAt(n, after.plus(backoff)));
                if (n.attempts() >= ALERT_AFTER) {
                    log.error(
                            "ALERT dispute update {} still not delivered to {} after {} attempts",
                            n.id(),
                            n.issuerCode(),
                            n.attempts());
                }
                log.warn(
                        "Dispute update {} not delivered to {} (attempt {}); retrying in {}",
                        n.id(),
                        n.issuerCode(),
                        n.attempts(),
                        backoff);
            }
        }
        return delivered;
    }

    /** One pass of the sweeper. Returns how many disputes it closed. */
    public int closeLapsedOnce() {
        return service.closeLapsed();
    }

    private boolean send(DisputeRepository.DueNotification n) {
        try {
            RegistryService.IssuerConnection issuer = registry.connection(n.issuerCode());
            Dispute dispute = service.find(n.disputeId()).orElseThrow();
            String updateId = PublicId.encode(PublicId.DISPUTE_UPDATE, n.id());
            Map<String, Object> update =
                    Map.of("updateId", updateId, "event", n.event(), "dispute", DisputeView.forIssuer(dispute));
            return issuers.deliverDisputeUpdate(issuer, updateId, update);
        } catch (RuntimeException e) {
            log.error("Dispute update {} could not be sent", n.id(), e);
            return false;
        }
    }

    @Component
    @ConditionalOnProperty(name = "network.disputes.scheduler-enabled", havingValue = "true")
    static class Schedule {
        private final DisputeWorkers workers;

        Schedule(DisputeWorkers workers) {
            this.workers = workers;
        }

        @Scheduled(fixedDelayString = "${network.disputes.outbox-interval}")
        void deliver() {
            workers.deliverOnce();
        }

        @Scheduled(fixedDelayString = "${network.disputes.deadline-interval}")
        void sweep() {
            workers.closeLapsedOnce();
        }
    }
}
