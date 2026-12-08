package dev.fourparty.neobank.dispute;

import dev.fourparty.neobank.error.ApiException;
import dev.fourparty.neobank.error.ErrorCode;
import dev.fourparty.neobank.ledger.LedgerRepository;
import dev.fourparty.neobank.ledger.LedgerService;
import dev.fourparty.neobank.ledger.Posting;
import dev.fourparty.neobank.ledger.TransactionType;
import dev.fourparty.neobank.web.PublicId;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Card disputes, issuer side (N6; ADR 0036). The customer disputes a completed card payment; a worker
 * files it with the network by our id (so a retry is safe); the network's answer and every update it
 * pushes are applied the same way: the dispute moves forward to the network's state, and each of the
 * network's money records gets exactly one posting.
 *
 * <p>Money follows the network's records: a CHARGEBACK and an ARBITRATION ruled for us credit the
 * customer, from what we owe the network (it pays us at settlement); a REPRESENTMENT takes it back.
 * For an account closed since, credits wait in UNAPPLIED_REFUNDS and debits go to CARD_LOSSES.
 */
@Service
public class DisputeService {

    private static final Logger log = LoggerFactory.getLogger(DisputeService.class);
    private static final int BATCH = 10;
    private static final Duration LEASE = Duration.ofSeconds(60);
    private static final Map<String, Integer> ORDER =
            Map.of("SUBMITTING", 0, "OPEN", 1, "REPRESENTED", 2, "ARBITRATION", 3, "CLOSED", 4);

    private final DisputeRepository disputes;
    private final NetworkDisputeClient network;
    private final LedgerService ledger;
    private final LedgerRepository ledgerAccounts;
    private final TransactionTemplate transactions;
    private final Clock clock;

    DisputeService(
            DisputeRepository disputes,
            NetworkDisputeClient network,
            LedgerService ledger,
            LedgerRepository ledgerAccounts,
            PlatformTransactionManager transactionManager,
            Clock clock) {
        this.disputes = disputes;
        this.network = network;
        this.ledger = ledger;
        this.ledgerAccounts = ledgerAccounts;
        this.transactions = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    /**
     * Opens a dispute on a payment the customer made with one of their cards and was charged for. Runs
     * inside the caller's (idempotent) transaction; the network hears of it from the worker.
     */
    public CardDispute create(UUID userId, UUID transactionId, Long amountMinor, String reasonCode, String note) {
        DisputeRepository.Disputable payment = disputes.lockDisputable(userId, transactionId)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such card payment."));
        if (payment.clearedMinor() == 0) {
            throw new ApiException(ErrorCode.NOT_DISPUTABLE, "Only a completed card payment can be disputed.");
        }
        if (payment.accountClosed()) {
            throw new ApiException(ErrorCode.NOT_DISPUTABLE, "The account this payment was made from is closed.");
        }
        if (payment.alreadyDisputed()) {
            throw new ApiException(ErrorCode.NOT_DISPUTABLE, "This payment is already disputed.");
        }
        long left = payment.clearedMinor() - payment.refundedMinor();
        if (left <= 0) {
            throw new ApiException(ErrorCode.NOT_DISPUTABLE, "This payment was refunded in full.");
        }
        long amount = amountMinor == null ? left : amountMinor;
        if (amount > left) {
            throw new ApiException(
                    ErrorCode.DISPUTE_EXCEEDS_PAYMENT, "At most " + left + " of this payment can be disputed.");
        }
        UUID id = disputes.insert(
                userId, payment.authorizationId(), amount, payment.currency(), reasonCode, note, clock.instant());
        log.info("Dispute {} opened for {} {}", id, amount, payment.currency());
        return disputes.find(id).orElseThrow();
    }

    public List<CardDispute> list(UUID userId) {
        return disputes.forUser(userId, 100);
    }

    public CardDispute get(UUID userId, UUID id) {
        return disputes.find(id).filter(d -> d.userId().equals(userId)).orElseThrow(DisputeService::notFound);
    }

    /** One pass of the filing worker. Returns how many disputes the network took. */
    public int fileOnce() {
        Instant now = clock.instant();
        List<UUID> due = transactions.execute(status -> disputes.claimSubmitting(now, now.plus(LEASE), BATCH));
        int filed = 0;
        for (UUID id : due) {
            CardDispute d = disputes.find(id).orElseThrow();
            NetworkDisputeClient.Answer answer = network.file(
                    PublicId.encode(PublicId.DISPUTE, d.id()),
                    d.originalMessageId(),
                    d.amountMinor(),
                    d.currency(),
                    d.reasonCode(),
                    d.note());
            switch (answer) {
                case NetworkDisputeClient.Answer.Done done -> {
                    try {
                        apply(id, done.dispute());
                        filed++;
                    } catch (RuntimeException e) {
                        // The rest of the batch goes on; this one is tried again when its lease ends.
                        log.error("Dispute {} was filed but couldn't be applied; retrying", id, e);
                    }
                }
                case NetworkDisputeClient.Answer.Refused refused ->
                    transactions.executeWithoutResult(status -> {
                        if (disputes.reject(id, refused.code(), clock.instant()) == 1) {
                            log.warn("Dispute {} refused by the network: {}", id, refused.code());
                        }
                    });
                case NetworkDisputeClient.Answer.Unavailable unavailable -> {
                    Duration backoff = Duration.ofSeconds(Math.min(60, 1L << Math.min(d.attempts(), 6)));
                    transactions.executeWithoutResult(
                            status -> disputes.retryAt(id, clock.instant().plus(backoff)));
                    log.warn("Dispute {} not filed ({}); retrying in {}", id, unavailable.why(), backoff);
                }
            }
        }
        return filed;
    }

    /** The customer accepts the merchant's evidence: the merchant keeps the money. */
    public CardDispute accept(UUID userId, UUID id) {
        return answer(userId, id, "ISSUER_ACCEPTED", network::accept);
    }

    /** The customer asks the network to decide. */
    public CardDispute escalate(UUID userId, UUID id) {
        return answer(userId, id, "ARBITRATION", network::escalate);
    }

    private CardDispute answer(
            UUID userId, UUID id, String done, java.util.function.Function<String, NetworkDisputeClient.Answer> call) {
        CardDispute d = get(userId, id);
        boolean alreadyDone = done.equals(d.status()) || done.equals(d.closedReason());
        if (alreadyDone) {
            return d;
        }
        if (!d.status().equals("REPRESENTED")) {
            throw new ApiException(ErrorCode.INVALID_TRANSITION, "The dispute is " + d.status() + ".");
        }
        // The network call runs with no transaction open; the network repeats a step safely.
        return switch (call.apply(d.networkDisputeId())) {
            case NetworkDisputeClient.Answer.Done answered -> apply(id, answered.dispute());
            case NetworkDisputeClient.Answer.Refused refused ->
                throw new ApiException(
                        ErrorCode.INVALID_TRANSITION, "The card network refused: " + refused.code() + ".");
            case NetworkDisputeClient.Answer.Unavailable unavailable ->
                throw new ApiException(ErrorCode.NETWORK_UNAVAILABLE, "The card network did not answer; try again.");
        };
    }

    /**
     * A dispute update the network pushed (issuer.yaml {@code DisputeUpdate}). Found by the network's id
     * or, if the update came before the answer to our filing, by ours. False if it is no dispute of ours.
     */
    public boolean receive(NetworkDispute update) {
        Optional<UUID> id = disputes.idByNetworkId(update.networkId())
                .or(() -> Optional.ofNullable(update.issuerDisputeId())
                        .flatMap(ours -> PublicId.decode(PublicId.DISPUTE, ours)));
        if (id.isEmpty() || disputes.find(id.get()).isEmpty()) {
            log.error(
                    "Dispute update for {} ({}) matches no dispute of ours",
                    update.networkId(),
                    update.issuerDisputeId());
            return false;
        }
        apply(id.get(), update);
        return true;
    }

    /**
     * Moves the dispute forward to the network's state (never back: updates may come out of order) and
     * posts each money record the network has made and we haven't, in one transaction.
     */
    CardDispute apply(UUID id, NetworkDispute n) {
        return transactions.execute(status -> {
            CardDispute d = disputes.lock(id).orElseThrow();
            if (d.status().equals("REJECTED")) {
                log.error("The network sent {} for dispute {}, which it refused", n.status(), id);
                return d;
            }
            Instant now = clock.instant();
            Integer rank = ORDER.get(n.status());
            if (rank == null) {
                // A status added to the contract later (issuer-api.yaml: new values may come in a minor
                // version): keep ours, but still post the money its fields say has moved (N6 reviews).
                log.error(
                        "ALERT: dispute {} has status {}, which we don't know; kept as {}", id, n.status(), d.status());
            } else if (rank >= ORDER.get(d.status())) {
                if (disputes.apply(id, d.status(), n, now) != 1) {
                    throw new IllegalStateException("Dispute " + id + " changed while applying");
                }
            }
            credit(d, "CHARGEBACK", TransactionType.CARD_CHARGEBACK, "Dispute: ", now);
            if (n.evidence() != null) {
                debit(d, now);
            }
            if ("ARBITRATION".equals(n.closedReason()) && "ISSUER_WON".equals(n.outcome())) {
                credit(d, "ARBITRATION", TransactionType.CARD_ARBITRATION, "Dispute won: ", now);
            }
            return disputes.find(id).orElseThrow();
        });
    }

    private void credit(CardDispute d, String type, TransactionType ledgerType, String prefix, Instant now) {
        if (disputes.posted(d.id(), type)) {
            return;
        }
        boolean closed = disputes.accountClosed(d.accountId());
        UUID to = closed ? internal("UNAPPLIED_REFUNDS_", d.currency()) : d.accountId();
        UUID transaction = ledger.post(
                ledgerType,
                prefix + d.merchantName(),
                List.of(
                        Posting.forcedDebit(
                                internal("NETWORK_SETTLEMENT_", d.currency()), d.amountMinor(), d.currency()),
                        Posting.forcedCredit(to, d.amountMinor(), d.currency())));
        disputes.insertPosting(d.id(), type, d.amountMinor(), d.currency(), closed, transaction, now);
        log.info("Dispute {}: {} of {} credited", d.id(), type, d.amountMinor());
    }

    /** The merchant represented: the chargeback's money goes back to the network. */
    private void debit(CardDispute d, Instant now) {
        if (disputes.posted(d.id(), "REPRESENTMENT")) {
            return;
        }
        boolean closed = disputes.accountClosed(d.accountId());
        UUID from = closed ? internal("CARD_LOSSES_", d.currency()) : d.accountId();
        UUID transaction = ledger.post(
                TransactionType.CARD_REPRESENTMENT,
                "Merchant contested: " + d.merchantName(),
                List.of(
                        Posting.forcedDebit(from, d.amountMinor(), d.currency()),
                        Posting.credit(internal("NETWORK_SETTLEMENT_", d.currency()), d.amountMinor(), d.currency())));
        disputes.insertPosting(d.id(), "REPRESENTMENT", d.amountMinor(), d.currency(), closed, transaction, now);
        log.info("Dispute {}: representment of {} debited", d.id(), d.amountMinor());
    }

    private UUID internal(String prefix, String currency) {
        return ledgerAccounts
                .findInternalAccount(prefix + currency)
                .orElseThrow(() -> new IllegalStateException("No " + prefix + currency + " account"));
    }

    static ApiException notFound() {
        return new ApiException(ErrorCode.NOT_FOUND, "No such dispute.");
    }
}
