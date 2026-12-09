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

    /**
     * Opens an account in another currency (N7), with no IBAN: money reaches it by exchange. In the
     * IdempotentExecutor's transaction (MANDATORY). One per currency, by the unique index; asking again
     * for one the user has is {@code 409 ACCOUNT_ALREADY_OPEN}.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Account openCurrencyAccount(UUID userId, String currency, java.util.Set<String> supported, Instant now) {
        if (currency.equals(properties.mainCurrency()) || !supported.contains(currency)) {
            // The main account only ever opens with the identity check's approval, with its IBAN.
            throw new ApiException(ErrorCode.CURRENCY_NOT_SUPPORTED, currency + " isn't a currency Cais holds.");
        }
        if (accounts.findCustomerAccounts(userId).stream()
                .anyMatch(a -> a.currency().equals(currency))) {
            throw new ApiException(ErrorCode.ACCOUNT_ALREADY_OPEN, "You already have a " + currency + " account.");
        }
        try {
            return accounts.saveAndFlush(Account.customer(userId, currency, null, now));
        } catch (org.springframework.dao.DataIntegrityViolationException e) {
            // Another request opened it a moment ago (the unique index on user and currency).
            throw new ApiException(ErrorCode.ACCOUNT_ALREADY_OPEN, "You already have a " + currency + " account.");
        }
    }

    /** The currency of the main account, the one with the IBAN and the cards (EUR). */
    public String mainCurrency() {
        return properties.mainCurrency();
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

    /** The customer account with this IBAN, in any status. */
    @Transactional(readOnly = true)
    public java.util.Optional<Account> findByIban(String iban) {
        return accounts.findCustomerAccountByIban(iban);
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
        // Money still on its way (a withdrawal not yet settled, or settled but still returnable) could
        // need to come back into the account; a closed account couldn't take it. Checked after the
        // close's UPDATE, which waited for any withdrawal touching the account, so none is missed.
        if (accounts.hasOperationsInProgress(userId)) {
            throw new ApiException(
                    ErrorCode.OPERATIONS_IN_PROGRESS,
                    "Money is still on its way to or from an account; try again once it has arrived.");
        }
        // Assets are worth money too, and only an open account can receive what they sell for (N8).
        if (accounts.hasHoldings(userId)) {
            throw new ApiException(ErrorCode.HOLDINGS_NOT_EMPTY, "Sell every investment before closing.");
        }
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
