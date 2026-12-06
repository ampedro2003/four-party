package dev.fourparty.neobank.operation;

import dev.fourparty.neobank.account.Account;
import dev.fourparty.neobank.account.AccountService;
import dev.fourparty.neobank.account.AccountStatus;
import dev.fourparty.neobank.ledger.LedgerRepository;
import dev.fourparty.neobank.ledger.LedgerService;
import dev.fourparty.neobank.ledger.Posting;
import dev.fourparty.neobank.ledger.TransactionType;
import dev.fourparty.neobank.operation.OperationRepository.Operation;
import dev.fourparty.neobank.rail.CardProvider;
import dev.fourparty.neobank.rail.ExternalBank;
import dev.fourparty.neobank.rail.ExternalBank.OutgoingTransfer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Drives external operations forward (ADR 0014). Each run:
 *
 * <ol>
 *   <li>claims due operations (a lease, so no other worker takes them), committed at once;
 *   <li>for each, asks the external bank, <b>outside any database transaction</b>;
 *   <li>records what it learned in a new transaction: a guarded status change and, in the same
 *       transaction, the ledger posting that goes with it. If the guarded change updates nothing, another
 *       worker already did it, and no money moves;
 *   <li>then collects incoming transfers.
 * </ol>
 *
 * Withdrawal states and their postings:
 *
 * <pre>
 * PENDING   --bank accepts-->   SUBMITTED   (no posting: the money already left the balance on request)
 * PENDING   --bank rejects-->   FAILED      REVERSAL: in transit -x, customer +x
 * SUBMITTED --bank settles-->   COMPLETED   WITHDRAWAL_SETTLED: in transit -x, external bank +x
 * SUBMITTED --bank rejects-->   FAILED      REVERSAL
 * COMPLETED --bank returns-->   RETURNED    WITHDRAWAL_RETURN: external bank -x, customer +x
 * </pre>
 *
 * Card top-up states and their postings (no money moves before approval):
 *
 * <pre>
 * PENDING   --provider accepts--> SUBMITTED  (no posting)
 * PENDING   --declined-->         FAILED     (no posting)
 * SUBMITTED --approved-->         COMPLETED  CARD_TOP_UP: card provider -x, customer +x
 * SUBMITTED --declined-->         FAILED     (no posting)
 * </pre>
 *
 * Money back to the customer is a forced credit (ADR 0010): the bank owes it whatever the account's state,
 * so a FROZEN account still gets it. A CLOSED one can't, which is why an account can't be closed while
 * an operation is still being worked on.
 */
@Component
public class OperationWorker {

    private static final Logger log = LoggerFactory.getLogger(OperationWorker.class);

    static final String EXTERNAL_BANK = "EXTERNAL_BANK_";

    static final String CARD_PROVIDER = "CARD_PROVIDER_";

    private final OperationRepository operations;
    private final ExternalBank bank;
    private final CardProvider cards;
    private final LedgerService ledgerService;
    private final LedgerRepository ledger;
    private final AccountService accounts;
    private final OperationProperties properties;
    private final TransactionTemplate transaction;
    private final Clock clock;

    public OperationWorker(
            OperationRepository operations,
            ExternalBank bank,
            CardProvider cards,
            LedgerService ledgerService,
            LedgerRepository ledger,
            AccountService accounts,
            OperationProperties properties,
            PlatformTransactionManager transactionManager,
            Clock clock) {
        this.operations = operations;
        this.bank = bank;
        this.cards = cards;
        this.ledgerService = ledgerService;
        this.ledger = ledger;
        this.accounts = accounts;
        this.properties = properties;
        this.transaction = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    /** One pass. Returns how many operations it looked at, for tests. Never throws for one bad operation. */
    public int runOnce() {
        Instant now = clock.instant();
        List<Operation> due = operations.claimDue(now, now.plus(properties.lease()), properties.batchSize());
        for (Operation operation : due) {
            try {
                advance(operation);
            } catch (RuntimeException e) {
                // A timeout, a database error, anything: nothing was recorded for this step, so try again
                // later with the same key. The bank's idempotency makes the repeat safe.
                log.warn("Operation {} ({}): {}; retrying later", operation.id(), operation.status(), e.toString());
                operations.reschedule(operation, clock.instant().plus(backoff(operation)));
            }
        }
        collectIncoming();
        return due.size();
    }

    private void advance(Operation op) {
        String key = op.id().toString();
        if ("CARD_TOP_UP".equals(op.kind())) {
            advanceTopUp(op, key);
            return;
        }
        if (!"WITHDRAWAL".equals(op.kind())) {
            operations.reschedule(op, null); // nothing to do for other kinds
            return;
        }
        switch (op.status()) {
            case "PENDING" -> submit(op, key);
            case "SUBMITTED" ->
                followUp(
                        op,
                        bank.outgoing(key)
                                .orElseThrow(() -> new IllegalStateException(
                                        "The bank has no record of a transfer it accepted: " + key)));
            case "COMPLETED" -> watchForReturn(op, key);
            default -> operations.reschedule(op, null);
        }
    }

    /** PENDING: send it (again). Repeating is safe: the bank answers a known key with the first result. */
    private void submit(Operation op, String key) {
        boolean tooOld = clock.instant().isAfter(op.createdAt().plus(properties.giveUpAfter()));
        if (tooOld && bank.cancel(key)) {
            // We've tried long enough and the bank confirms nothing was or will be sent under this key
            // (a late send with it is now refused): give the money back. Asking "do you have it?" would not
            // do: a slow send from a worker whose lease ran out could still land after the answer.
            fail(op, "PENDING", "RAIL_UNAVAILABLE");
            return;
        }
        OperationRepository.Destination to = operations.destination(op.bankAccountId());
        ExternalBank.SendResult result = bank.send(key, to.iban(), to.holderName(), op.amountMinor(), op.currency());
        switch (result) {
            case ExternalBank.SendResult.Accepted accepted -> {
                if (operations.transition(
                                op.id(),
                                "PENDING",
                                "SUBMITTED",
                                accepted.reference(),
                                null,
                                nextPoll(op),
                                clock.instant())
                        == 0) {
                    // Another worker moved it first. That is fine if it also saw the bank accept; if it
                    // refunded instead, money went out twice. cancel() makes that impossible, so say so loudly.
                    log.error(
                            "Operation {}: bank accepted the transfer but the operation had already moved on", op.id());
                }
            }
            case ExternalBank.SendResult.Rejected rejected -> fail(op, "PENDING", rejected.failureCode());
        }
    }

    /** SUBMITTED: has the bank settled or refused it yet? */
    private void followUp(Operation op, OutgoingTransfer transfer) {
        switch (transfer.state()) {
            case PENDING -> operations.reschedule(op, nextPoll(op));
            case REJECTED -> fail(op, "SUBMITTED", transfer.failureCode());
            case SETTLED -> complete(op);
            case RETURNED -> {
                // Settled and returned before we looked: record both steps, in order.
                complete(op);
                giveBack(op, transfer.failureCode());
            }
        }
    }

    /** COMPLETED: the money can still come back for a while after settling. */
    private void watchForReturn(Operation op, String key) {
        Optional<OutgoingTransfer> transfer = bank.outgoing(key);
        if (transfer.isPresent() && transfer.get().state() == ExternalBank.OutgoingState.RETURNED) {
            giveBack(op, transfer.get().failureCode());
        } else if (clock.instant().isAfter(op.updatedAt().plus(properties.returnWindow()))) {
            operations.reschedule(op, null); // past the window: stop watching
        } else {
            operations.reschedule(op, nextPoll(op));
        }
    }

    private void fail(Operation op, String from, String failureCode) {
        transaction.executeWithoutResult(status -> {
            if (operations.transition(op.id(), from, "FAILED", null, failureCode, null, clock.instant()) == 0) {
                return; // someone else moved it; they own the money too
            }
            ledgerService.post(
                    TransactionType.REVERSAL,
                    "Withdrawal refunded",
                    op.transactionId(),
                    List.of(
                            Posting.forcedDebit(
                                    internal(WithdrawalService.IN_TRANSIT, op), op.amountMinor(), op.currency()),
                            Posting.forcedCredit(op.accountId(), op.amountMinor(), op.currency())));
        });
    }

    private void complete(Operation op) {
        transaction.executeWithoutResult(status -> {
            Instant now = clock.instant();
            if (operations.transition(
                            op.id(), "SUBMITTED", "COMPLETED", null, null, now.plus(properties.pollInterval()), now)
                    == 0) {
                return;
            }
            ledgerService.post(
                    TransactionType.WITHDRAWAL_SETTLED,
                    "Withdrawal settled",
                    List.of(
                            Posting.forcedDebit(
                                    internal(WithdrawalService.IN_TRANSIT, op), op.amountMinor(), op.currency()),
                            Posting.credit(internal(EXTERNAL_BANK, op), op.amountMinor(), op.currency())));
        });
    }

    private void giveBack(Operation op, String failureCode) {
        transaction.executeWithoutResult(status -> {
            if (operations.transition(op.id(), "COMPLETED", "RETURNED", null, failureCode, null, clock.instant())
                    == 0) {
                return;
            }
            ledgerService.post(
                    TransactionType.WITHDRAWAL_RETURN,
                    "Withdrawal returned",
                    List.of(
                            Posting.forcedDebit(internal(EXTERNAL_BANK, op), op.amountMinor(), op.currency()),
                            Posting.forcedCredit(op.accountId(), op.amountMinor(), op.currency())));
        });
    }

    // --- Card top-ups

    private void advanceTopUp(Operation op, String key) {
        switch (op.status()) {
            case "PENDING" -> charge(op, key);
            case "SUBMITTED" -> {
                CardProvider.Charge charge = cards.charge(key)
                        .orElseThrow(() -> new IllegalStateException(
                                "The card provider has no record of a charge it accepted: " + key));
                switch (charge.state()) {
                    case PENDING -> operations.reschedule(op, nextPoll(op));
                    case DECLINED -> declineTopUp(op, "SUBMITTED", charge.failureCode());
                    case APPROVED -> approveTopUp(op);
                }
            }
            default -> operations.reschedule(op, null);
        }
    }

    /** PENDING: charge the card (again; the provider answers a known key with the first result). */
    private void charge(Operation op, String key) {
        boolean tooOld = clock.instant().isAfter(op.createdAt().plus(properties.giveUpAfter()));
        if (tooOld && cards.cancel(key)) {
            // The card is never charged under this key. Keep the real reason if the provider had declined it.
            String reason = cards.charge(key)
                    .map(CardProvider.Charge::failureCode)
                    .filter(code -> code != null && !code.equals("CANCELLED"))
                    .orElse("RAIL_UNAVAILABLE");
            declineTopUp(op, "PENDING", reason);
            return;
        }
        CardProvider.ChargeResult result =
                cards.charge(key, operations.card(op.fundingCardId()).token(), op.amountMinor(), op.currency());
        switch (result) {
            case CardProvider.ChargeResult.Accepted accepted -> {
                if (operations.transition(
                                op.id(),
                                "PENDING",
                                "SUBMITTED",
                                accepted.reference(),
                                null,
                                nextPoll(op),
                                clock.instant())
                        == 0) {
                    log.error("Operation {}: charge accepted but the operation had already moved on", op.id());
                }
            }
            case CardProvider.ChargeResult.Declined declined -> declineTopUp(op, "PENDING", declined.failureCode());
        }
    }

    /** Nothing was charged, so nothing moves: only the status. */
    private void declineTopUp(Operation op, String from, String failureCode) {
        if (operations.transition(op.id(), from, "FAILED", null, failureCode, null, clock.instant()) == 0) {
            log.warn("Operation {}: declined, but another worker had already moved it", op.id());
        }
    }

    /**
     * Approved: post the money and complete, in one transaction. The posting comes first because the
     * operation must name it (a CHECK: a completed top-up has its posting); if the guarded transition then
     * changes nothing, another worker already did it and this posting is rolled back. The customer's side is
     * a forced credit: the card was charged, so the money is theirs even if the account was frozen since.
     */
    private void approveTopUp(Operation op) {
        transaction.executeWithoutResult(status -> {
            UUID transactionId = ledgerService.post(
                    TransactionType.CARD_TOP_UP,
                    "From " + operations.card(op.fundingCardId()).label(),
                    List.of(
                            Posting.forcedDebit(internal(CARD_PROVIDER, op), op.amountMinor(), op.currency()),
                            Posting.forcedCredit(op.accountId(), op.amountMinor(), op.currency())));
            if (operations.transition(
                            op.id(), "SUBMITTED", "COMPLETED", null, null, transactionId, null, clock.instant())
                    == 0) {
                status.setRollbackOnly();
            }
        });
    }

    /**
     * Incoming transfers: credit each to the account with that IBAN, or send it back. The credit and the
     * operation row commit together; the unique bank reference makes a second credit impossible. Only
     * after that commit is the bank told, so a crash in between just means the next run finds the
     * transfer again, sees it was already credited, and tells the bank then.
     */
    private void collectIncoming() {
        for (ExternalBank.IncomingTransfer transfer : bank.incoming(properties.batchSize())) {
            boolean credited;
            try {
                credited = creditIncoming(transfer);
            } catch (RuntimeException e) {
                log.warn("Incoming transfer {}: {}; retrying later", transfer.reference(), e.toString());
                continue;
            }
            bank.acknowledgeIncoming(transfer.reference(), credited);
        }
    }

    /** True if credited now or earlier; false if it must go back to the sender. */
    private boolean creditIncoming(ExternalBank.IncomingTransfer transfer) {
        if (operations.incomingExists(transfer.reference())) {
            // Credited by an earlier run that died before telling the bank. Whatever the account's state is
            // now (it may have been frozen since), the money is the customer's: never send it back.
            return true;
        }
        Optional<Account> account = accounts.findByIban(transfer.iban())
                .filter(a -> a.status() == AccountStatus.ACTIVE && a.currency().equals(transfer.currency()));
        if (account.isEmpty()) {
            return false; // no such IBAN here, or the account can't receive money: return it
        }
        Account to = account.get();
        Boolean result = transaction.execute(status -> {
            Instant now = clock.instant();
            UUID transactionId = ledgerService.post(
                    TransactionType.INCOMING_TRANSFER,
                    "From " + transfer.senderName(),
                    List.of(
                            Posting.forcedDebit(
                                    ledger.findInternalAccount(EXTERNAL_BANK + transfer.currency())
                                            .orElseThrow(),
                                    transfer.amountMinor(),
                                    transfer.currency()),
                            // A plain credit: if the account was frozen or closed a moment ago, this throws,
                            // the transaction rolls back, and the next run sends the money back.
                            Posting.credit(to.id(), transfer.amountMinor(), transfer.currency())));
            boolean first = operations
                    .insertIncoming(
                            to.userId(),
                            to.id(),
                            transfer.amountMinor(),
                            transfer.currency(),
                            transfer.reference(),
                            transactionId,
                            now)
                    .isPresent();
            if (!first) {
                status.setRollbackOnly(); // credited by an earlier run: undo this second posting
            }
            return true;
        });
        return Boolean.TRUE.equals(result);
    }

    private UUID internal(String prefix, Operation op) {
        return ledger.findInternalAccount(prefix + op.currency())
                .orElseThrow(() -> new IllegalStateException("No internal account " + prefix + op.currency()));
    }

    private Instant nextPoll(Operation op) {
        return clock.instant().plus(properties.pollInterval());
    }

    /** 1 s, 2 s, 4 s … per attempt, capped at {@code maxBackoff}. */
    private Duration backoff(Operation op) {
        int exponent = Math.min(Math.max(op.attempts() - 1, 0), 20);
        Duration wait = Duration.ofSeconds(1L << exponent);
        return wait.compareTo(properties.maxBackoff()) > 0 ? properties.maxBackoff() : wait;
    }
}
