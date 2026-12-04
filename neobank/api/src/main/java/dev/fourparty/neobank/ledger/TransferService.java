package dev.fourparty.neobank.ledger;

import dev.fourparty.neobank.account.Account;
import dev.fourparty.neobank.account.AccountService;
import dev.fourparty.neobank.account.AccountStatus;
import dev.fourparty.neobank.error.ApiException;
import dev.fourparty.neobank.error.ErrorCode;
import dev.fourparty.neobank.user.UserService;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Money from one Cais user to another (N2 design, "Transfers between users"). Internal and synchronous:
 * one ledger transaction, {@code sender −x (voluntary debit), recipient +x}, plus the {@code transfers}
 * row that says who sent it and carries the note.
 */
@Service
public class TransferService {

    /** Same range as a top-up: 1 cent to €10,000. */
    static final long MIN_AMOUNT_MINOR = 1;

    static final long MAX_AMOUNT_MINOR = 1_000_000;

    static final int MAX_NOTE_CHARACTERS = 140;

    private final LedgerService ledgerService;
    private final LedgerRepository ledger;
    private final AccountService accounts;
    private final UserService users;
    private final Clock clock;

    public TransferService(
            LedgerService ledgerService,
            LedgerRepository ledger,
            AccountService accounts,
            UserService users,
            Clock clock) {
        this.ledgerService = ledgerService;
        this.ledger = ledger;
        this.accounts = accounts;
        this.users = users;
        this.clock = clock;
    }

    /**
     * Runs inside the IdempotentExecutor's transaction (MANDATORY): the key, both balance changes, the
     * ledger rows and the transfers row commit together or not at all. Returns the transfer as the
     * sender's history shows it.
     *
     * <p>The checks below choose a clear error; none of them is what keeps the money right. That is the
     * job of the two balance UPDATEs inside {@link LedgerService#post}: the sender's only succeeds if the
     * account is ACTIVE and holds enough ({@code balance_minor >= x}), the recipient's only if it is
     * ACTIVE, each checked atomically against the latest committed row. LedgerService runs them in
     * ascending account id order, so a transfer from A to B and one from B to A at the same moment lock
     * the two rows in the same order and can't deadlock (ADR 0011).
     *
     * @param note already trimmed by the caller; null or blank means none
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public LedgerRepository.HistoryEntry transfer(
            UUID senderId, UUID fromAccountId, UUID recipientId, long amountMinor, String currency, String note) {
        if (amountMinor < MIN_AMOUNT_MINOR || amountMinor > MAX_AMOUNT_MINOR) {
            throw new ApiException(
                    ErrorCode.AMOUNT_OUT_OF_RANGE,
                    "A transfer is between 1 and 1000000 minor units (0.01 to 10,000.00).");
        }
        String cleanNote = note == null || note.isBlank() ? null : note.strip();
        if (cleanNote != null && cleanNote.codePointCount(0, cleanNote.length()) > MAX_NOTE_CHARACTERS) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "A note is at most 140 characters.");
        }
        if (cleanNote != null && cleanNote.codePoints().anyMatch(Character::isISOControl)) {
            // The note is shown to another person: no line breaks or invisible control characters.
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "A note can't contain control characters.");
        }
        if (senderId.equals(recipientId)) {
            throw new ApiException(ErrorCode.CANNOT_TRANSFER_TO_SELF, "You can't send money to yourself.");
        }
        // Locks both users' rows (FOR SHARE) until commit: a block or close of either one waits for this
        // transfer, or this transfer waits for it and then sees the new status. Users are locked before
        // accounts, the same order as closing a user, so the two can't deadlock.
        if (users.statusOf(recipientId).isEmpty()) {
            throw new ApiException(ErrorCode.USER_NOT_FOUND, "No such recipient.");
        }
        if (!users.lockWhileActive(List.of(senderId, recipientId))) {
            throw new ApiException(
                    ErrorCode.USER_NOT_ACTIVE, "Both the sender and the recipient must be active users.");
        }
        Account from = accounts.get(senderId, fromAccountId); // 404 if not the sender's
        if (!from.currency().equals(currency)) {
            throw new ApiException(
                    ErrorCode.CURRENCY_MISMATCH, "This account holds " + from.currency() + ", not " + currency + ".");
        }

        Account to = accounts.list(recipientId).stream()
                .filter(account -> account.currency().equals(currency))
                .filter(account -> account.status() == AccountStatus.ACTIVE)
                .findFirst()
                .orElseThrow(() -> new ApiException(
                        ErrorCode.ACCOUNT_NOT_ACTIVE, "The recipient has no open " + currency + " account."));

        UUID transactionId = ledgerService.post(
                TransactionType.TRANSFER,
                "Transfer",
                List.of(
                        Posting.voluntaryDebit(from.id(), amountMinor, currency),
                        Posting.credit(to.id(), amountMinor, currency)));
        ledger.insertTransfer(transactionId, from.id(), to.id(), cleanNote, clock.instant());

        return ledger.findHistoryEntry(from.id(), transactionId)
                .orElseThrow(() -> new IllegalStateException("Entry just written is missing"));
    }
}
