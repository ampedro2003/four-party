package dev.fourparty.neobank.operation;

import dev.fourparty.neobank.account.Account;
import dev.fourparty.neobank.account.AccountService;
import dev.fourparty.neobank.bankaccount.BankAccount;
import dev.fourparty.neobank.bankaccount.BankAccountService;
import dev.fourparty.neobank.error.ApiException;
import dev.fourparty.neobank.error.ErrorCode;
import dev.fourparty.neobank.ledger.LedgerRepository;
import dev.fourparty.neobank.ledger.LedgerService;
import dev.fourparty.neobank.ledger.Posting;
import dev.fourparty.neobank.ledger.TransactionType;
import dev.fourparty.neobank.user.UserService;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Asking for a withdrawal (N2 design, "Linked bank accounts and withdrawals"; ADR 0014). The request only
 * takes the money out of the balance, into "in transit", and records the operation as PENDING; the
 * worker talks to the external bank afterwards. Nothing external is called here.
 */
@Service
public class WithdrawalService {

    static final long MIN_AMOUNT_MINOR = 1;

    static final long MAX_AMOUNT_MINOR = 1_000_000;

    static final String IN_TRANSIT = "BANK_OUT_IN_TRANSIT_";

    private final LedgerService ledgerService;
    private final LedgerRepository ledger;
    private final AccountService accounts;
    private final BankAccountService bankAccounts;
    private final UserService users;
    private final OperationRepository operations;
    private final Clock clock;

    public WithdrawalService(
            LedgerService ledgerService,
            LedgerRepository ledger,
            AccountService accounts,
            BankAccountService bankAccounts,
            UserService users,
            OperationRepository operations,
            Clock clock) {
        this.ledgerService = ledgerService;
        this.ledger = ledger;
        this.accounts = accounts;
        this.bankAccounts = bankAccounts;
        this.users = users;
        this.operations = operations;
        this.clock = clock;
    }

    /**
     * Inside the IdempotentExecutor's transaction (MANDATORY): the key, the debit, the ledger rows and the
     * PENDING operation commit together. The debit is voluntary (ADR 0010): the balance UPDATE only
     * succeeds if the account is ACTIVE and covers the amount, checked atomically. The user's row is
     * locked FOR SHARE first, as for transfers, so a block or close can't slip in between.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public OperationRepository.Operation withdraw(
            UUID userId, UUID accountId, UUID bankAccountId, long amountMinor, String currency) {
        if (amountMinor < MIN_AMOUNT_MINOR || amountMinor > MAX_AMOUNT_MINOR) {
            throw new ApiException(
                    ErrorCode.AMOUNT_OUT_OF_RANGE,
                    "A withdrawal is between 1 and 1000000 minor units (0.01 to 10,000.00).");
        }
        if (!users.lockWhileActive(List.of(userId))) {
            throw new ApiException(ErrorCode.USER_NOT_ACTIVE, "Only verified, active users can withdraw.");
        }
        Account account = accounts.get(userId, accountId); // 404 if not theirs
        if (!account.currency().equals(currency)) {
            throw new ApiException(
                    ErrorCode.CURRENCY_MISMATCH,
                    "This account holds " + account.currency() + ", not " + currency + ".");
        }
        BankAccount destination = bankAccounts.getActive(userId, bankAccountId); // 404 if not theirs or removed
        UUID inTransit = ledger.findInternalAccount(IN_TRANSIT + currency)
                .orElseThrow(() -> new IllegalStateException("No in-transit account for " + currency));

        Instant now = clock.instant();
        UUID transactionId = ledgerService.post(
                TransactionType.WITHDRAWAL,
                "To " + destination.holderName() + " ••"
                        + destination.iban().substring(destination.iban().length() - 4),
                List.of(
                        Posting.voluntaryDebit(accountId, amountMinor, currency),
                        // Internal: no cached balance, the rule only states the sign.
                        Posting.credit(inTransit, amountMinor, currency)));
        UUID operationId = operations.insertWithdrawal(
                userId, accountId, amountMinor, currency, destination.id(), transactionId, now);
        return operations
                .findOwned(userId, operationId)
                .orElseThrow(() -> new IllegalStateException("Operation just written is missing"));
    }

    @Transactional(readOnly = true)
    public OperationRepository.Operation get(UUID userId, UUID operationId) {
        return operations
                .findOwned(userId, operationId)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such operation."));
    }
}
