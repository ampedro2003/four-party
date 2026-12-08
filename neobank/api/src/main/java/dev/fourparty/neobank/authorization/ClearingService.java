package dev.fourparty.neobank.authorization;

import dev.fourparty.neobank.ledger.LedgerRepository;
import dev.fourparty.neobank.ledger.LedgerService;
import dev.fourparty.neobank.ledger.Posting;
import dev.fourparty.neobank.ledger.TransactionType;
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
 * Applies the network's clearing records (N5 design; ADRs 0019, 0028, 0030). Each record in its own
 * transaction, under its authorization's message lock (the same lock as authorizing, reversing and
 * expiring it), and idempotent by its clearing id: a resent batch, even one arriving while the first
 * delivery is still being applied, posts each record once.
 *
 * <ul>
 *   <li>Hold still there (APPROVED): the cleared amount goes from the holds account to what we owe the
 *       network; any uncaptured rest goes back to the customer (a partial capture).
 *   <li>Hold already released (REVERSED, EXPIRED): a late presentment. The customer is debited directly,
 *       even into a negative balance (ADR 0010): the network has checked the record, and the merchant is
 *       paid either way. If the customer has closed the account since, the bank takes the loss
 *       (CARD_LOSSES, LATE_CLOSED) for a human to recover (N6).
 *   <li>No such authorization, or one that can't be cleared: recorded as UNMATCHED, nothing posted, for a
 *       human to look at (disputes, N6).
 * </ul>
 */
@Service
public class ClearingService {

    private static final Logger log = LoggerFactory.getLogger(ClearingService.class);

    private final AuthorizationRepository authorizations;
    private final AuthorizationService authorizationService;
    private final LedgerService ledger;
    private final LedgerRepository ledgerAccounts;
    private final TransactionTemplate transactions;
    private final Clock clock;

    public ClearingService(
            AuthorizationRepository authorizations,
            AuthorizationService authorizationService,
            LedgerService ledger,
            LedgerRepository ledgerAccounts,
            PlatformTransactionManager transactionManager,
            Clock clock) {
        this.authorizations = authorizations;
        this.authorizationService = authorizationService;
        this.ledger = ledger;
        this.ledgerAccounts = ledgerAccounts;
        this.transactions = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    public record ClearingRecord(
            String clearingId, String originalMessageId, long amountMinor, String currency, boolean refund) {
        public ClearingRecord(String clearingId, String originalMessageId, long amountMinor, String currency) {
            this(clearingId, originalMessageId, amountMinor, currency, false);
        }
    }

    /** Applies every record; throws if any fails, so the network sends the batch again. */
    public void apply(String batchId, List<ClearingRecord> records) {
        List<RuntimeException> failures = new ArrayList<>();
        for (ClearingRecord record : records) {
            try {
                transactions.executeWithoutResult(status -> apply(batchId, record));
            } catch (RuntimeException e) {
                log.error("Clearing record {} of batch {} not applied", record.clearingId(), batchId, e);
                failures.add(e);
            }
        }
        if (!failures.isEmpty()) {
            throw new IllegalStateException(failures.size() + " clearing records of " + batchId + " not applied");
        }
    }

    private void apply(String batchId, ClearingRecord record) {
        authorizations.lockMessage(record.originalMessageId());
        if (authorizations.clearingExists(record.clearingId())) {
            return; // applied before
        }
        Instant now = clock.instant();
        Optional<Authorization> found = authorizations.find(record.originalMessageId());
        if (record.refund()) {
            refund(batchId, record, found, now);
            return;
        }
        String outcome;
        if (found.isEmpty() || !clearable(found.get(), record)) {
            log.error(
                    "Clearing record {} for {} matches no clearable authorization; recorded, nothing posted",
                    record.clearingId(),
                    record.originalMessageId());
            authorizations.insertClearing(
                    record.clearingId(),
                    batchId,
                    record.originalMessageId(),
                    null,
                    record.amountMinor(),
                    record.currency(),
                    "UNMATCHED",
                    now);
            return;
        }
        Authorization authorization = found.get();
        if (authorization.status().equals("APPROVED")) {
            outcome = fromHold(authorization, record, now);
        } else if (authorizations.accountClosed(authorization.accountId())) {
            outcome = lateOnClosedAccount(authorization, record, now);
        } else {
            outcome = late(authorization, record, now);
        }
        authorizations.insertClearing(
                record.clearingId(),
                batchId,
                record.originalMessageId(),
                authorization.id(),
                record.amountMinor(),
                record.currency(),
                outcome,
                now);
    }

    /** Approved or released, not cleared before, same currency, at most the authorized amount. */
    private static boolean clearable(Authorization a, ClearingRecord record) {
        return a.clearingTransactionId() == null
                && List.of("APPROVED", "REVERSED", "EXPIRED").contains(a.status())
                && a.currency().equals(record.currency())
                && record.amountMinor() <= a.amountMinor();
    }

    private String fromHold(Authorization approved, ClearingRecord record, Instant now) {
        UUID holds = internal("CARD_HOLDS_", approved.currency());
        UUID network = internal("NETWORK_SETTLEMENT_", approved.currency());
        UUID clearing = ledger.post(
                TransactionType.CARD_CLEARING,
                approved.merchantName(),
                List.of(
                        Posting.forcedDebit(holds, record.amountMinor(), approved.currency()),
                        Posting.credit(network, record.amountMinor(), approved.currency())));
        long rest = approved.amountMinor() - record.amountMinor();
        UUID release = rest == 0
                ? null
                : authorizationService.postRelease(approved, rest, "Released: " + approved.merchantName());
        if (authorizations.markClearedFromHold(approved.id(), record.amountMinor(), clearing, release, now) != 1) {
            throw new IllegalStateException("Authorization " + approved.messageId() + " changed while clearing");
        }
        log.info("Authorization {} cleared for {} (released {})", approved.messageId(), record.amountMinor(), rest);
        return "FROM_HOLD";
    }

    private String late(Authorization released, ClearingRecord record, Instant now) {
        UUID network = internal("NETWORK_SETTLEMENT_", released.currency());
        UUID clearing = ledger.post(
                TransactionType.CARD_CLEARING,
                released.merchantName(),
                List.of(
                        Posting.forcedDebit(released.accountId(), record.amountMinor(), released.currency()),
                        Posting.credit(network, record.amountMinor(), released.currency())));
        if (authorizations.markClearedLate(released.id(), record.amountMinor(), clearing, now) != 1) {
            throw new IllegalStateException("Authorization " + released.messageId() + " changed while clearing");
        }
        log.warn(
                "Authorization {} ({}) cleared late for {}: customer debited directly",
                released.messageId(),
                released.status(),
                record.amountMinor());
        return "LATE";
    }

    /**
     * A late presentment after the customer closed the account (money review of N5): a closed account
     * takes no posting, so the bank pays the network from CARD_LOSSES and a human chases it (N6).
     */
    private String lateOnClosedAccount(Authorization released, ClearingRecord record, Instant now) {
        UUID losses = internal("CARD_LOSSES_", released.currency());
        UUID network = internal("NETWORK_SETTLEMENT_", released.currency());
        UUID clearing = ledger.post(
                TransactionType.CARD_CLEARING,
                released.merchantName(),
                List.of(
                        Posting.forcedDebit(losses, record.amountMinor(), released.currency()),
                        Posting.credit(network, record.amountMinor(), released.currency())));
        if (authorizations.markClearedLate(released.id(), record.amountMinor(), clearing, now) != 1) {
            throw new IllegalStateException("Authorization " + released.messageId() + " changed while clearing");
        }
        log.error(
                "Authorization {} cleared late for {} on a closed account: booked to card losses",
                released.messageId(),
                record.amountMinor());
        return "LATE_CLOSED";
    }

    /**
     * A merchant's refund (ADR 0033): the network will pay it to us at settlement, so it goes from what we
     * owe the network to the customer. A refund for an account closed since waits in UNAPPLIED_REFUNDS
     * for a human. One that matches no cleared authorization, or more than is left to refund, posts
     * nothing and is UNMATCHED (the network checks the same, so it means our records disagree).
     */
    private void refund(String batchId, ClearingRecord record, Optional<Authorization> found, Instant now) {
        Optional<AuthorizationRepository.Refundable> refundable = found.flatMap(a -> authorizations.refundable(a.id()));
        boolean matches = refundable.isPresent()
                && found.get().currency().equals(record.currency())
                && record.amountMinor()
                        <= refundable.get().clearedMinor() - refundable.get().refundedMinor();
        if (!matches) {
            log.error(
                    "Refund {} for {} matches no refundable payment; recorded, nothing posted",
                    record.clearingId(),
                    record.originalMessageId());
            authorizations.insertClearing(
                    record.clearingId(),
                    batchId,
                    record.originalMessageId(),
                    null,
                    record.amountMinor(),
                    record.currency(),
                    "UNMATCHED",
                    "REFUND",
                    null,
                    now);
            return;
        }
        Authorization paid = found.get();
        boolean closed = authorizations.accountClosed(paid.accountId());
        UUID network = internal("NETWORK_SETTLEMENT_", paid.currency());
        UUID to = closed ? internal("UNAPPLIED_REFUNDS_", paid.currency()) : paid.accountId();
        UUID transaction = ledger.post(
                TransactionType.CARD_REFUND,
                "Refund: " + paid.merchantName(),
                List.of(
                        Posting.forcedDebit(network, record.amountMinor(), paid.currency()),
                        Posting.forcedCredit(to, record.amountMinor(), paid.currency())));
        authorizations.insertClearing(
                record.clearingId(),
                batchId,
                record.originalMessageId(),
                paid.id(),
                record.amountMinor(),
                record.currency(),
                closed ? "REFUND_CLOSED" : "REFUND",
                "REFUND",
                transaction,
                now);
        if (closed) {
            log.error("Refund {} for a closed account booked to unapplied refunds", record.clearingId());
        } else {
            log.info("Refund {} of {} credited for {}", record.clearingId(), record.amountMinor(), paid.messageId());
        }
    }

    private UUID internal(String prefix, String currency) {
        return ledgerAccounts
                .findInternalAccount(prefix + currency)
                .orElseThrow(() -> new IllegalStateException("No " + prefix + currency + " account"));
    }
}
