package dev.fourparty.neobank.operation;

import dev.fourparty.neobank.account.Account;
import dev.fourparty.neobank.account.AccountService;
import dev.fourparty.neobank.account.AccountStatus;
import dev.fourparty.neobank.error.ApiException;
import dev.fourparty.neobank.error.ErrorCode;
import dev.fourparty.neobank.fundingcard.FundingCard;
import dev.fourparty.neobank.fundingcard.FundingCardService;
import dev.fourparty.neobank.user.UserService;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Asking for a card top-up (N2 design; ADR 0014). The request only records a PENDING operation: no money
 * moves until the card provider approves the charge, and the worker does the talking. Nothing external is
 * called here.
 */
@Service
public class CardTopUpService {

    private final AccountService accounts;
    private final FundingCardService cards;
    private final UserService users;
    private final OperationRepository operations;
    private final Clock clock;

    public CardTopUpService(
            AccountService accounts,
            FundingCardService cards,
            UserService users,
            OperationRepository operations,
            Clock clock) {
        this.accounts = accounts;
        this.cards = cards;
        this.users = users;
        this.operations = operations;
        this.clock = clock;
    }

    /**
     * Inside the IdempotentExecutor's transaction (MANDATORY): the key and the PENDING operation commit
     * together. The account must be ACTIVE now; if it is frozen before the charge is approved, the money
     * still arrives (a forced credit: the customer paid it), and closing waits for the operation to finish.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public OperationRepository.Operation topUp(
            UUID userId, UUID accountId, UUID fundingCardId, long amountMinor, String currency) {
        if (amountMinor < WithdrawalService.MIN_AMOUNT_MINOR || amountMinor > WithdrawalService.MAX_AMOUNT_MINOR) {
            throw new ApiException(
                    ErrorCode.AMOUNT_OUT_OF_RANGE,
                    "A top-up is between 1 and 1000000 minor units (0.01 to 10,000.00).");
        }
        if (!users.lockWhileActive(List.of(userId))) {
            throw new ApiException(ErrorCode.USER_NOT_ACTIVE, "Only verified, active users can top up.");
        }
        Account account = accounts.get(userId, accountId); // 404 if not theirs
        if (account.status() != AccountStatus.ACTIVE) {
            throw new ApiException(ErrorCode.ACCOUNT_NOT_ACTIVE, "This account can't receive money now.");
        }
        if (!account.currency().equals(currency)) {
            throw new ApiException(
                    ErrorCode.CURRENCY_MISMATCH,
                    "This account holds " + account.currency() + ", not " + currency + ".");
        }
        FundingCard card = cards.getActive(userId, fundingCardId); // 404 if not theirs or removed
        UUID id = operations.insertCardTopUp(userId, accountId, amountMinor, currency, card.id(), clock.instant());
        return operations
                .findOwned(userId, id)
                .orElseThrow(() -> new IllegalStateException("Operation just written is missing"));
    }
}
