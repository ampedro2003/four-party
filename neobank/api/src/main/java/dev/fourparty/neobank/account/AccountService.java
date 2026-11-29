package dev.fourparty.neobank.account;

import dev.fourparty.neobank.error.ApiException;
import dev.fourparty.neobank.error.ErrorCode;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Opening, reading and closing customer accounts. */
@Service
public class AccountService {

    private final AccountRepository accounts;
    private final AccountProperties properties;

    public AccountService(AccountRepository accounts, AccountProperties properties) {
        this.accounts = accounts;
        this.properties = properties;
    }

    /**
     * Opens the user's main (EUR) account with a fresh IBAN. Called by the identity check right after the
     * guarded approval, in the same transaction (MANDATORY): either the user becomes ACTIVE with an
     * account, or neither happens. The unique index on (user_id, currency) makes a second EUR account
     * for the same user impossible even if this were ever called twice.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Account openMainAccount(UUID userId, Instant now) {
        String iban =
                Iban.portuguese(properties.ibanBankCode(), properties.ibanBranchCode(), accounts.nextAccountNumber());
        return accounts.saveAndFlush(Account.customer(userId, properties.mainCurrency(), iban, now));
    }

    @Transactional(readOnly = true)
    public List<Account> list(UUID userId) {
        return accounts.findCustomerAccounts(userId);
    }

    @Transactional(readOnly = true)
    public Account get(UUID userId, UUID accountId) {
        return accounts.findCustomerAccount(accountId, userId)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such account."));
    }

    /**
     * Closes all the user's accounts, as part of closing the user (same transaction, MANDATORY). Every
     * ACTIVE account with a zero balance is closed in one guarded update; if any account is still open
     * afterwards, the whole close fails and the transaction rolls back (the user stays open too). The
     * error says why, from what is actually there:
     *
     * <ul>
     *   <li>money in an account → {@code 422 BALANCE_NOT_ZERO};
     *   <li>otherwise a FROZEN account (a bank-side stop), or one whose status changed while we closed
     *       (for example unfrozen a moment ago) → {@code 409 ACCOUNT_NOT_ACTIVE}, safe to retry.
     * </ul>
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void closeAllForUser(UUID userId, Instant now) {
        accounts.closeEmptyActiveAccounts(userId, now);
        List<Account> stillOpen = accounts.findOpenCustomerAccounts(userId);
        if (stillOpen.isEmpty()) {
            return;
        }
        boolean holdsMoney =
                stillOpen.stream().anyMatch(account -> account.balanceMinor() != null && account.balanceMinor() != 0);
        if (holdsMoney) {
            throw new ApiException(
                    ErrorCode.BALANCE_NOT_ZERO, "Every account must have a zero balance before closing.");
        }
        throw new ApiException(
                ErrorCode.ACCOUNT_NOT_ACTIVE,
                "An account is frozen or changed while closing, so the user can't be closed now.");
    }
}
