package dev.fourparty.processor.dispute;

import dev.fourparty.processor.error.ApiException;
import dev.fourparty.processor.error.ErrorCode;
import dev.fourparty.processor.merchant.Merchant;
import dev.fourparty.processor.payment.NetworkClient;
import dev.fourparty.processor.webhook.WebhookEvents;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Disputes of our merchants' payments (PR7 design; the network's side is ADR 0036). The network owns
 * each dispute: we poll its changes and keep every dispute at the newest state we have heard of, and the
 * merchant answers through us (accept, or represent with evidence), which we pass on synchronously.
 *
 * <p>Money doesn't move here: the network settles each step as a line of a settlement report, which
 * {@code SettlementService} books. Here we only keep what an open dispute holds of its payment, so a
 * refund can't give the same money back twice (acquirer.yaml).
 */
@Service
public class DisputeService {

    private static final Logger log = LoggerFactory.getLogger(DisputeService.class);

    /** Changes read per request to the network; a poll keeps reading while pages are full. */
    static final int PAGE = 100;

    private static final String MESSAGE_PREFIX = "pay-";

    private final DisputeRepository disputes;
    private final NetworkClient network;
    private final WebhookEvents events;
    private final TransactionTemplate transactions;
    private final Clock clock;

    DisputeService(
            DisputeRepository disputes,
            NetworkClient network,
            WebhookEvents events,
            PlatformTransactionManager transactionManager,
            Clock clock) {
        this.disputes = disputes;
        this.network = network;
        this.events = events;
        this.transactions = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    /**
     * Reads every dispute change since the last poll and applies it. Each page is applied in one
     * transaction with the cursor, which is checked not to have moved meanwhile (another poll got there
     * first: this one reads again from where that one left off). Returns how many changes it applied.
     * The page's payments are locked first, sorted, as settlement locks them, so the two can't deadlock.
     */
    public int poll() {
        int applied = 0;
        while (true) {
            long after = disputes.cursor();
            Optional<NetworkClient.DisputeChanges> changes = network.disputeChanges(after, PAGE);
            if (changes.isEmpty()) {
                log.warn("The network didn't list dispute changes; trying next poll");
                return applied;
            }
            NetworkClient.DisputeChanges page = changes.get();
            Integer done = transactions.execute(status -> {
                if (disputes.lockCursor() != after) {
                    return -1;
                }
                disputes.lockPayments(page.disputes().stream()
                        .map(d -> paymentId(d.originalMessageId()))
                        .flatMap(Optional::stream)
                        .toList());
                Instant now = clock.instant();
                int n = 0;
                for (NetworkClient.NetworkDispute d : page.disputes()) {
                    if (apply(d, now)) {
                        n++;
                    }
                }
                disputes.moveCursor(page.nextAfter(), now);
                return n;
            });
            if (done == null) {
                return applied;
            }
            if (done < 0) {
                continue; // another poll moved the cursor: read again from there
            }
            applied += done;
            if (page.disputes().size() < PAGE || page.nextAfter() <= after) {
                return applied;
            }
        }
    }

    /**
     * Keeps the network's dispute if it is newer than ours (by its sequence). Locks the payment first,
     * then the dispute (the order settlement uses). True if anything changed.
     */
    boolean apply(NetworkClient.NetworkDispute d, Instant now) {
        Optional<UUID> paymentId = paymentId(d.originalMessageId());
        Optional<UUID> merchantId = paymentId.flatMap(disputes::lockPayment);
        Optional<Dispute> existing = disputes.lockByNetworkId(d.id());
        if (existing.isEmpty()) {
            if (merchantId.isEmpty()) {
                log.error(
                        "ALERT: dispute {} names {}, which is no payment of ours; kept for a human",
                        d.id(),
                        d.originalMessageId());
                disputes.insert(d, null, null, now);
                return true;
            }
            UUID id = disputes.insert(d, merchantId.get(), paymentId.get(), now);
            if (Dispute.holds(d.outcome())) {
                disputes.hold(paymentId.get(), d.amountMinor());
            }
            record(id, WebhookEvents.DISPUTE_CREATED, now);
            if ("CLOSED".equals(d.status())) {
                record(id, WebhookEvents.DISPUTE_CLOSED, now); // first seen closed: still announced
            }
            return true;
        }
        Dispute before = existing.get();
        if (d.sequence() <= before.sequence() || !disputes.update(before.id(), d, now)) {
            return false; // an older state than ours, or the same one again
        }
        if (before.paymentId() != null && Dispute.holds(before.outcome()) != Dispute.holds(d.outcome())) {
            disputes.hold(before.paymentId(), Dispute.holds(d.outcome()) ? d.amountMinor() : -d.amountMinor());
        }
        if (before.merchantId() != null && !before.status().equals(d.status())) {
            record(
                    before.id(),
                    "CLOSED".equals(d.status()) ? WebhookEvents.DISPUTE_CLOSED : WebhookEvents.DISPUTE_UPDATED,
                    now);
        }
        return true;
    }

    private void record(UUID id, String type, Instant now) {
        Dispute dispute = disputes.find(id).orElseThrow();
        events.record(dispute.merchantId(), type, DisputeController.DisputeResponse.from(dispute), now);
    }

    public List<Dispute> latest(Merchant merchant) {
        return disputes.latest(merchant.id(), 100);
    }

    public Dispute get(Merchant merchant, UUID id) {
        return disputes.find(merchant.id(), id).orElseThrow(DisputeService::notFound);
    }

    /** The merchant gives in: the cardholder keeps the money. */
    public Dispute accept(Merchant merchant, UUID id) {
        Dispute d = get(merchant, id);
        return answered(d, network.acceptDispute(d.networkDisputeId()));
    }

    /** The merchant contests the chargeback with evidence; the money comes back unless the issuer escalates. */
    public Dispute represent(Merchant merchant, UUID id, String evidence) {
        Dispute d = get(merchant, id);
        return answered(d, network.representDispute(d.networkDisputeId(), evidence));
    }

    /**
     * The network's answer, applied like any change it tells us of; the merchant gets the dispute as we
     * now have it. The network decides what is allowed (its state is the truth), and repeating an answer
     * is safe: it returns the dispute as it is.
     */
    private Dispute answered(Dispute d, NetworkClient.DisputeAnswer answer) {
        return switch (answer) {
            case NetworkClient.DisputeDone done -> {
                transactions.executeWithoutResult(status -> apply(done.dispute(), clock.instant()));
                yield disputes.find(d.id()).orElseThrow();
            }
            case NetworkClient.DisputeRefused refused ->
                throw new ApiException(
                        ErrorCode.INVALID_TRANSITION,
                        "The card network refused: "
                                + (refused.code() == null ? "HTTP " + refused.status() : refused.code())
                                + ". The dispute is " + d.status() + ".");
            case NetworkClient.DisputeUnavailable unavailable ->
                throw new ApiException(ErrorCode.NETWORK_UNAVAILABLE, "The card network did not answer; try again.");
        };
    }

    /** Our message id for a payment's authorization is {@code pay-<payment uuid>} (ADR 0025). */
    static Optional<UUID> paymentId(String messageId) {
        if (messageId == null || !messageId.startsWith(MESSAGE_PREFIX)) {
            return Optional.empty();
        }
        try {
            return Optional.of(UUID.fromString(messageId.substring(MESSAGE_PREFIX.length())));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    private static ApiException notFound() {
        return new ApiException(ErrorCode.NOT_FOUND, "No such dispute.");
    }
}
