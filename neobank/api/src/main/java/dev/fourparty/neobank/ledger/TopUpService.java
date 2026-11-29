package dev.fourparty.neobank.ledger;

import dev.fourparty.neobank.account.Account;
import dev.fourparty.neobank.account.AccountService;
import dev.fourparty.neobank.error.ApiException;
import dev.fourparty.neobank.error.ErrorCode;
import dev.fourparty.neobank.user.UserService;
import dev.fourparty.neobank.user.UserStatus;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The mocked top-up: money arrives from outside the bank (in reality a card or a bank transfer, N2).
 * Booked as {@code FUNDING_<currency> −x, customer account +x}: the funding account runs negative by
 * design, and the money is never created from nothing (CLAUDE.md rule 5).
 */
@Service
public class TopUpService {

    /** 1 cent to €10,000 per top-up (design doc, API). */
    static final long MIN_AMOUNT_MINOR = 1;

    static final long MAX_AMOUNT_MINOR = 1_000_000;

    private final LedgerService ledgerService;
    private final LedgerRepository ledger;
    private final AccountService accounts;
    private final UserService users;

    public TopUpService(
            LedgerService ledgerService, LedgerRepository ledger, AccountService accounts, UserService users) {
        this.ledgerService = ledgerService;
        this.ledger = ledger;
        this.accounts = accounts;
        this.users = users;
    }

    /**
     * Runs inside the IdempotentExecutor's transaction (MANDATORY), so the ledger rows, the balance
     * change and the idempotency key commit together. Returns the new transaction as this account's
     * history shows it.
     *
     * <p>The account status is not checked here but inside the balance UPDATE ({@code ... AND status =
     * 'ACTIVE'}), so a close or freeze that commits a moment earlier is always respected; the user status
     * check below is a plain read, which is enough because BLOCKED and CLOSED users are already refused
     * on every request.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public LedgerRepository.HistoryEntry topUp(UUID userId, UUID accountId, long amountMinor, String currency) {
        if (amountMinor < MIN_AMOUNT_MINOR || amountMinor > MAX_AMOUNT_MINOR) {
            throw new ApiException(
                    ErrorCode.AMOUNT_OUT_OF_RANGE,
                    "A top-up is between 1 and 1000000 minor units (0.01 to 10,000.00).");
        }
        if (users.statusOf(userId).orElse(null) != UserStatus.ACTIVE) {
            throw new ApiException(ErrorCode.USER_NOT_ACTIVE, "Only verified, active users can top up.");
        }
        Account account = accounts.get(userId, accountId); // 404 if not theirs
        if (!account.currency().equals(currency)) {
            throw new ApiException(
                    ErrorCode.CURRENCY_MISMATCH,
                    "This account holds " + account.currency() + ", not " + currency + ".");
        }
        UUID funding = ledger.findInternalAccount("FUNDING_" + currency)
                .orElseThrow(() -> new IllegalStateException("No funding account for " + currency));

        UUID transactionId = ledgerService.post(
                TransactionType.TOP_UP,
                "Top-up",
                List.of(
                        // The bank's funding account has no cached balance; the rule only states the sign.
                        Posting.forcedDebit(funding, amountMinor, currency),
                        Posting.credit(accountId, amountMinor, currency)));

        return ledger.findHistoryEntry(accountId, transactionId)
                .orElseThrow(() -> new IllegalStateException("Entry just written is missing"));
    }
}
