package dev.fourparty.neobank.bankaccount;

import dev.fourparty.neobank.account.AccountProperties;
import dev.fourparty.neobank.account.Iban;
import dev.fourparty.neobank.error.ApiException;
import dev.fourparty.neobank.error.ErrorCode;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Linking, listing and removing a user's accounts at other banks. */
@Service
public class BankAccountService {

    static final int MAX_ACTIVE = 5;

    private final BankAccountRepository bankAccounts;
    private final AccountProperties accountProperties;
    private final Clock clock;

    public BankAccountService(BankAccountRepository bankAccounts, AccountProperties accountProperties, Clock clock) {
        this.bankAccounts = bankAccounts;
        this.accountProperties = accountProperties;
        this.clock = clock;
    }

    /**
     * Links a bank account, inside the idempotency transaction (MANDATORY). The IBAN is checked here
     * (format and mod-97), not by asking the external bank: whether the account really exists is only
     * known when money is sent (ADR 0014). The user row is locked first, so the limit of five holds even
     * for parallel requests; a duplicate active IBAN is caught by the database's unique index.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public BankAccount link(UUID userId, String rawIban, String rawHolderName) {
        String iban = Iban.normalize(rawIban);
        if (!Iban.isValid(iban)) {
            throw new ApiException(ErrorCode.IBAN_INVALID, "This isn't a valid IBAN.");
        }
        if (isCais(iban)) {
            throw new ApiException(ErrorCode.IBAN_IS_CAIS, "This is a Cais account: send a transfer instead.");
        }
        String holderName = rawHolderName == null ? "" : rawHolderName.strip();
        if (holderName.isEmpty() || holderName.codePointCount(0, holderName.length()) > 100) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "holderName must be 1 to 100 characters.");
        }

        bankAccounts.lockUser(userId);
        if (bankAccounts.countActive(userId) >= MAX_ACTIVE) {
            throw new ApiException(
                    ErrorCode.TOO_MANY_BANK_ACCOUNTS, "At most " + MAX_ACTIVE + " bank accounts can be linked.");
        }
        try {
            return bankAccounts.saveAndFlush(BankAccount.active(userId, iban, holderName, clock.instant()));
        } catch (DataIntegrityViolationException e) {
            throw new ApiException(ErrorCode.BANK_ACCOUNT_ALREADY_LINKED, "This IBAN is already linked.");
        }
    }

    @Transactional(readOnly = true)
    public List<BankAccount> list(UUID userId) {
        return bankAccounts.findActive(userId);
    }

    /** A bank account of this user that money can be sent to now; 404 otherwise. */
    @Transactional(readOnly = true)
    public BankAccount getActive(UUID userId, UUID bankAccountId) {
        return bankAccounts
                .findOwned(bankAccountId, userId)
                .filter(BankAccount::isActive)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such bank account."));
    }

    /**
     * Removes a bank account (status REMOVED; the row stays for history and for withdrawals already on
     * their way to it). Removing one that is already removed succeeds again, so a retry is harmless;
     * someone else's, or a missing one, is 404.
     */
    @Transactional
    public void remove(UUID userId, UUID bankAccountId) {
        if (bankAccounts.findOwned(bankAccountId, userId).isEmpty()) {
            throw new ApiException(ErrorCode.NOT_FOUND, "No such bank account.");
        }
        bankAccounts.remove(bankAccountId, userId, clock.instant());
    }

    /** One of our own IBANs: Portugal, with our bank code in positions 5 to 8 (see {@link Iban}). */
    private boolean isCais(String iban) {
        return iban.startsWith("PT")
                && iban.length() == 25
                && iban.substring(4, 8).equals(accountProperties.ibanBankCode());
    }
}
