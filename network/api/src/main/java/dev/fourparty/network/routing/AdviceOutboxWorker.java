package dev.fourparty.network.routing;

import dev.fourparty.network.registry.RegistryService;
import dev.fourparty.network.token.TokenVault;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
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
 * Delivers stand-in advices to issuers until each is applied (ADR 0045), as the reversal outbox
 * delivers reversals (ADR 0023): claim with a lease, send, then mark delivered (erasing the card number)
 * or retry with backoff, 1 s doubling up to a minute.
 */
@Component
public class AdviceOutboxWorker {

    private static final Logger log = LoggerFactory.getLogger(AdviceOutboxWorker.class);
    private static final int BATCH = 20;
    private static final int SENDERS = 4;

    private final StandInRepository standIn;
    private final RegistryService registry;
    private final IssuerClient issuers;
    private final TokenVault vault;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final Duration lease;
    private final ExecutorService senders = Executors.newFixedThreadPool(
            SENDERS, Thread.ofPlatform().name("advice-sender-", 0).factory());

    public AdviceOutboxWorker(
            StandInRepository standIn,
            RegistryService registry,
            IssuerClient issuers,
            TokenVault vault,
            RoutingProperties properties,
            PlatformTransactionManager transactionManager,
            Clock clock) {
        this.standIn = standIn;
        this.registry = registry;
        this.issuers = issuers;
        this.vault = vault;
        this.transactions = new TransactionTemplate(transactionManager);
        this.clock = clock;
        // Longer than a whole batch can take, so no claim lapses while it is still being sent.
        this.lease = properties.issuerTimeout().multipliedBy(BATCH).plusSeconds(30);
    }

    /** One pass over the due advices. Returns how many were delivered. */
    public int runOnce() {
        return pass()[1];
    }

    /** Passes while each finds a full batch, as the reversal outbox does (PL6b). */
    public void drain() {
        while (pass()[0] == BATCH) {
            // keep going: more are due
        }
    }

    @PreDestroy
    void stop() throws InterruptedException {
        senders.shutdown();
        senders.awaitTermination(10, TimeUnit.SECONDS);
    }

    /** Claimed and delivered, in that order. */
    private int[] pass() {
        Instant now = clock.instant();
        List<StandInRepository.DueAdvice> due =
                transactions.execute(status -> standIn.claimDue(now, now.plus(lease), BATCH));
        List<Callable<Boolean>> sends = due.stream()
                .map(advice -> (Callable<Boolean>) () -> deliverOne(advice))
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
            return new int[] {0, delivered}; // shutting down: the leases bring the rest back later
        } catch (ExecutionException e) {
            throw new IllegalStateException("An advice send failed unexpectedly", e.getCause());
        }
        return new int[] {due.size(), delivered};
    }

    private boolean deliverOne(StandInRepository.DueAdvice advice) {
        boolean ok = send(advice);
        Instant after = clock.instant();
        if (ok) {
            transactions.executeWithoutResult(status -> standIn.delivered(advice, after));
        } else {
            Duration backoff = Duration.ofSeconds(Math.min(60, 1L << Math.min(advice.attempts() - 1, 6)));
            transactions.executeWithoutResult(status -> standIn.retryAt(advice, after.plus(backoff)));
            log.warn(
                    "Advice {} not delivered to {} (attempt {}); retrying in {}",
                    advice.id(),
                    advice.issuerCode(),
                    advice.attempts(),
                    backoff);
        }
        return ok;
    }

    /** One advice; any failure (unknown issuer, bad key, network) just means "retry later". */
    private boolean send(StandInRepository.DueAdvice a) {
        try {
            String originalMessageId = RoutingService.issuerMessageId(a.authorizationId());
            AuthorizationRequest request = new AuthorizationRequest(
                    originalMessageId,
                    a.stan(),
                    a.rrn(),
                    vault.decrypt(a.panCiphertext(), a.authorizationId()),
                    a.expMonth(),
                    a.expYear(),
                    null,
                    a.amountMinor(),
                    a.currency(),
                    a.entryMode(),
                    a.merchantName(),
                    a.mcc(),
                    a.merchantCity(),
                    a.merchantCountry(),
                    a.approvedAt(),
                    a.tokenized());
            return issuers.advise(
                    registry.connection(a.issuerCode()),
                    new IssuerClient.Advice(
                            "nwa-" + a.id(),
                            originalMessageId,
                            a.acquirerCode(),
                            request,
                            a.authorizationCode(),
                            a.approvedAt()));
        } catch (RuntimeException e) {
            log.error("Advice {} could not be sent", a.id(), e);
            return false;
        }
    }

    @Component
    @ConditionalOnProperty(name = "network.routing.outbox-scheduler-enabled", havingValue = "true")
    static class Schedule {
        private final AdviceOutboxWorker worker;

        Schedule(AdviceOutboxWorker worker) {
            this.worker = worker;
        }

        @Scheduled(fixedDelayString = "${network.routing.outbox-interval}")
        void run() {
            worker.drain();
        }
    }
}
