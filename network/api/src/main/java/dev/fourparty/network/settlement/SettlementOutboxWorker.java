package dev.fourparty.network.settlement;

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
 * Pushes settlement reports to issuers (ADR 0029), with the outbox pattern of the other workers: claim
 * with a lease, send with no transaction open, then mark delivered (fenced by the claim) or retry with
 * backoff. A report waits until its issuer's clearing for that cycle was delivered.
 */
@Component
public class SettlementOutboxWorker {

    private static final Logger log = LoggerFactory.getLogger(SettlementOutboxWorker.class);
    /** Small, so a whole claim is sent well within the lease (C4 review). */
    private static final int BATCH = 5;

    private static final int ALERT_AFTER = 10;
    private static final Duration LEASE = Duration.ofSeconds(30L * BATCH + 30);

    private final SettlementRepository settlement;
    private final SettlementService service;
    private final RegistryService registry;
    private final IssuerClient issuers;
    private final TransactionTemplate transactions;
    private final Clock clock;

    public SettlementOutboxWorker(
            SettlementRepository settlement,
            SettlementService service,
            RegistryService registry,
            IssuerClient issuers,
            PlatformTransactionManager transactionManager,
            Clock clock) {
        this.settlement = settlement;
        this.service = service;
        this.registry = registry;
        this.issuers = issuers;
        this.transactions = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    /** One pass: sends every due report once. Returns how many were delivered. */
    public int runOnce() {
        Instant now = clock.instant();
        List<SettlementRepository.DueReport> due =
                transactions.execute(status -> settlement.claimDue(now, now.plus(LEASE), BATCH));
        int delivered = 0;
        for (SettlementRepository.DueReport report : due) {
            boolean ok = send(report);
            Instant after = clock.instant();
            if (ok) {
                transactions.executeWithoutResult(status -> settlement.delivered(report, after));
                delivered++;
            } else {
                Duration backoff = Duration.ofSeconds(Math.min(60, 1L << Math.min(report.attempts() - 1, 6)));
                transactions.executeWithoutResult(status -> settlement.retryAt(report, after.plus(backoff)));
                if (report.attempts() >= ALERT_AFTER) {
                    log.error(
                            "ALERT settlement report {} still not delivered to {} after {} attempts",
                            report.positionId(),
                            report.issuerCode(),
                            report.attempts());
                }
                log.warn(
                        "Settlement report {} not delivered to {} (attempt {}); retrying in {}",
                        report.positionId(),
                        report.issuerCode(),
                        report.attempts(),
                        backoff);
            }
        }
        return delivered;
    }

    private boolean send(SettlementRepository.DueReport due) {
        try {
            RegistryService.IssuerConnection issuer = registry.connection(due.issuerCode());
            SettlementService.Report report = transactions.execute(status -> service.report(due.positionId(), true));
            return issuers.deliverSettlementReport(issuer, report.reportId(), report);
        } catch (RuntimeException e) {
            log.error("Settlement report {} could not be sent", due.positionId(), e);
            return false;
        }
    }

    @Component
    @ConditionalOnProperty(name = "network.settlement.outbox-scheduler-enabled", havingValue = "true")
    static class Schedule {
        private final SettlementOutboxWorker worker;

        Schedule(SettlementOutboxWorker worker) {
            this.worker = worker;
        }

        @Scheduled(fixedDelayString = "${network.settlement.outbox-interval}")
        void run() {
            worker.runOnce();
        }
    }
}
