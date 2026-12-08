package dev.fourparty.processor.clearing;

import dev.fourparty.processor.payment.NetworkClient;
import dev.fourparty.processor.payment.PaymentEvents;
import dev.fourparty.processor.webhook.WebhookEvents;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Presents captured payments to the network for payment (ADR 0031; the network's side is ADR 0028).
 *
 * <p>A run is recorded, with its payments, before it is sent, and sent outside any transaction. A lost
 * answer leaves it open: the next run sends the same batch again (same {@code batchId}, same records),
 * and the network replays its stored answer, so nothing is presented twice. Only once a run is answered
 * does a new one start. Each payment keeps its own outcome: ACCEPTED with the network's clearing id, or
 * REJECTED with the reason, for a human.
 */
@Service
public class ClearingService {

    private static final Logger log = LoggerFactory.getLogger(ClearingService.class);

    /** The network takes at most 500 records a batch (acquirer.yaml). */
    static final int BATCH = 500;

    /** At most this many batches per call, so one call can't run forever. */
    static final int MAX_BATCHES = 20;

    private final ClearingRepository runs;
    private final NetworkClient network;
    private final PaymentEvents events;
    private final TransactionTemplate transactions;
    private final Clock clock;

    ClearingService(
            ClearingRepository runs,
            NetworkClient network,
            PaymentEvents events,
            PlatformTransactionManager transactionManager,
            Clock clock) {
        this.runs = runs;
        this.network = network;
        this.events = events;
        this.transactions = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    /** A run as the admin API shows it. */
    public record RunSummary(
            UUID id,
            String batchId,
            String status,
            int recordCount,
            Integer accepted,
            Integer rejected,
            int attempts) {}

    /** The record id the processor gives a payment's clearing record (ADR 0031). */
    public static String recordId(UUID paymentId) {
        return "pay-" + paymentId;
    }

    /** The record id of a refund's clearing record (ADR 0033). */
    public static String refundRecordId(UUID refundId) {
        return "ref-" + refundId;
    }

    /**
     * Sends the open run if there is one, then new runs while there are captured payments to clear.
     * Stops at the first run the network doesn't answer. Returns every run it sent.
     */
    public List<RunSummary> run() {
        return run(MAX_BATCHES, true);
    }

    /**
     * Sends at most {@code maxBatches} batches: the open run first, then new ones if {@code startNew}.
     * The admin API sends one per call (each can take up to the clearing timeout); the retry schedule
     * only resends an open run.
     */
    public List<RunSummary> run(int maxBatches, boolean startNew) {
        List<RunSummary> sent = new ArrayList<>();
        for (int i = 0; i < maxBatches; i++) {
            Optional<Prepared> next = transactions.execute(status -> prepare(startNew));
            if (next == null || next.isEmpty()) {
                break;
            }
            Prepared prepared = next.get();
            NetworkClient.ClearingOutcome outcome = send(prepared);
            transactions.executeWithoutResult(status -> conclude(prepared, outcome));
            ClearingRepository.Run run = runs.find(prepared.runId());
            sent.add(new RunSummary(
                    run.id(),
                    run.batchId(),
                    run.status(),
                    run.recordCount(),
                    run.accepted(),
                    run.rejected(),
                    run.attempts()));
            if (!(outcome instanceof NetworkClient.ClearingAnswered)) {
                break; // no answer, or refused: try again next time (a refusal needs a human first)
            }
        }
        return sent;
    }

    private record Prepared(UUID runId, String batchId, List<NetworkClient.ClearingRecord> records) {}

    private Optional<Prepared> prepare(boolean startNew) {
        runs.lock();
        Instant now = clock.instant();
        Optional<UUID> runId = runs.openRun()
                .map(ClearingRepository.Run::id)
                .or(() -> startNew ? runs.startRun(BATCH, now) : Optional.empty());
        if (runId.isEmpty()) {
            return Optional.empty();
        }
        runs.attempted(runId.get());
        List<NetworkClient.ClearingRecord> records = runs.records(runId.get()).stream()
                .map(r -> new NetworkClient.ClearingRecord(
                        r.refund() ? refundRecordId(r.refundId()) : recordId(r.paymentId()),
                        dev.fourparty.processor.payment.PaymentService.messageId(r.paymentId()),
                        r.amountMinor(),
                        r.currency(),
                        r.refund()))
                .toList();
        return Optional.of(new Prepared(runId.get(), "clb-" + runId.get(), records));
    }

    private NetworkClient.ClearingOutcome send(Prepared prepared) {
        try {
            return network.submitClearing(prepared.batchId(), prepared.records());
        } catch (RuntimeException e) {
            log.error("Clearing batch {} could not be sent", prepared.batchId(), e);
            return new NetworkClient.ClearingUnknown();
        }
    }

    private void conclude(Prepared prepared, NetworkClient.ClearingOutcome outcome) {
        Instant now = clock.instant();
        switch (outcome) {
            case NetworkClient.ClearingUnknown unknown ->
                log.warn("No answer to clearing batch {}; it will be sent again", prepared.batchId());
            case NetworkClient.ClearingRefused refused -> {
                if (refused.status() == 401 || refused.status() == 403) {
                    // Our key, not the batch: once a human fixes the key, the same payments go again.
                    log.error(
                            "ALERT: clearing batch {} refused ({}): check the network key; its payments return to the queue",
                            prepared.batchId(),
                            refused.status());
                    runs.failed(prepared.runId(), now);
                } else {
                    // The batch itself broke the contract: sending it again would fail again and block
                    // every later payment, so its payments are held for a human (money review of PR5).
                    log.error(
                            "ALERT: clearing batch {} refused ({}); its payments are held for a human",
                            prepared.batchId(),
                            refused.status());
                    runs.refused(prepared.runId(), "BATCH_REFUSED_" + refused.status(), now);
                    runs.failRefundsOfRejectedSales(prepared.runId(), now)
                            .forEach(refund -> events.emitRefund(refund, WebhookEvents.REFUND_FAILED, now));
                }
            }
            case NetworkClient.ClearingAnswered answered -> {
                int accepted = 0;
                int rejected = 0;
                for (NetworkClient.RecordResult result : answered.records()) {
                    boolean isAccepted = result.status().equals("ACCEPTED")
                            // Accepted in an earlier batch: the network returns that record's clearing id.
                            || ("DUPLICATE_RECORD".equals(result.reason()) && result.clearingId() != null);
                    String reason = result.reason() == null ? result.status() : result.reason();
                    if (result.recordId().startsWith("ref-")) {
                        UUID refund = idOf(result.recordId());
                        if (isAccepted) {
                            runs.acceptRefund(prepared.runId(), refund, result.clearingId(), now);
                        } else if (runs.rejectRefund(prepared.runId(), refund, reason, now)) {
                            events.emitRefund(refund, WebhookEvents.REFUND_FAILED, now);
                        }
                    } else if (isAccepted) {
                        runs.accept(prepared.runId(), idOf(result.recordId()), result.clearingId(), now);
                    } else {
                        runs.reject(prepared.runId(), idOf(result.recordId()), reason, now);
                    }
                    if (isAccepted) {
                        accepted++;
                    } else {
                        log.error("Clearing record {} rejected: {}", result.recordId(), reason);
                        rejected++;
                    }
                }
                runs.failRefundsOfRejectedSales(prepared.runId(), now)
                        .forEach(refund -> events.emitRefund(refund, WebhookEvents.REFUND_FAILED, now));
                runs.answered(prepared.runId(), accepted, rejected, now);
                log.info("Clearing batch {}: {} accepted, {} rejected", prepared.batchId(), accepted, rejected);
            }
        }
    }

    private static UUID idOf(String recordId) {
        if (!recordId.startsWith("pay-") && !recordId.startsWith("ref-")) {
            throw new IllegalStateException("Not one of our record ids: " + recordId);
        }
        return UUID.fromString(recordId.substring(4));
    }
}
