package dev.fourparty.network.clearing;

import dev.fourparty.network.registry.RegistryService;
import dev.fourparty.network.routing.IssuerClient;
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
 * Delivers issuer clearing batches until each issuer answers 200 (ADR 0028), like the reversal outbox
 * (ADR 0023): claim with a lease in a short transaction, send with no transaction open, then mark
 * delivered or retry with backoff (1 s, 2 s, 4 s ... up to a minute). The issuer batch id never
 * changes, so a resend after a lost answer is applied once.
 */
@Component
public class ClearingOutboxWorker {

    private static final Logger log = LoggerFactory.getLogger(ClearingOutboxWorker.class);
    private static final int BATCH = 10;
    /** From this attempt on, every failure is logged as an alert. */
    private static final int ALERT_AFTER = 10;
    /** Longer than sending a whole claim can take (30 s per issuer batch at most). */
    private static final Duration LEASE = Duration.ofSeconds(30L * BATCH + 30);

    private final ClearingRepository clearing;
    private final RegistryService registry;
    private final IssuerClient issuers;
    private final TransactionTemplate transactions;
    private final Clock clock;

    public ClearingOutboxWorker(
            ClearingRepository clearing,
            RegistryService registry,
            IssuerClient issuers,
            PlatformTransactionManager transactionManager,
            Clock clock) {
        this.clearing = clearing;
        this.registry = registry;
        this.issuers = issuers;
        this.transactions = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    /** The issuer's id for one of the network's issuer clearing batches. */
    static String issuerBatchId(java.util.UUID id) {
        return "nwc-" + id;
    }

    /** One pass: sends every due issuer batch once. Returns how many were delivered. */
    public int runOnce() {
        Instant now = clock.instant();
        List<ClearingRepository.DueBatch> due =
                transactions.execute(status -> clearing.claimDue(now, now.plus(LEASE), BATCH));
        int delivered = 0;
        for (ClearingRepository.DueBatch batch : due) {
            boolean ok = send(batch);
            Instant after = clock.instant();
            if (ok) {
                transactions.executeWithoutResult(status -> clearing.delivered(batch, after));
                delivered++;
            } else {
                Duration backoff = Duration.ofSeconds(Math.min(60, 1L << Math.min(batch.attempts() - 1, 6)));
                transactions.executeWithoutResult(status -> clearing.retryAt(batch, after.plus(backoff)));
                if (batch.attempts() >= ALERT_AFTER) {
                    // An issuer that can't apply clearing also holds up its settlement report: page someone.
                    log.error(
                            "ALERT clearing batch {} still not delivered to {} after {} attempts",
                            batch.id(),
                            batch.issuerCode(),
                            batch.attempts());
                }
                log.warn(
                        "Clearing batch {} not delivered to {} (attempt {}); retrying in {}",
                        batch.id(),
                        batch.issuerCode(),
                        batch.attempts(),
                        backoff);
            }
        }
        return delivered;
    }

    private boolean send(ClearingRepository.DueBatch batch) {
        try {
            RegistryService.IssuerConnection issuer = registry.connection(batch.issuerCode());
            List<IssuerClient.ClearingRecord> records = clearing.records(batch.id());
            return issuers.applyClearing(issuer, issuerBatchId(batch.id()), records);
        } catch (RuntimeException e) {
            log.error("Clearing batch {} could not be sent", batch.id(), e);
            return false;
        }
    }

    @Component
    @ConditionalOnProperty(name = "network.clearing.outbox-scheduler-enabled", havingValue = "true")
    static class Schedule {
        private final ClearingOutboxWorker worker;

        Schedule(ClearingOutboxWorker worker) {
            this.worker = worker;
        }

        @Scheduled(fixedDelayString = "${network.clearing.outbox-interval}")
        void run() {
            worker.runOnce();
        }
    }
}
