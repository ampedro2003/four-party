package dev.fourparty.neobank.account;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code neobank.accounts.*}.
 *
 * @param mainCurrency the currency of the account opened on approval, which carries the IBAN (EUR)
 * @param ibanBankCode fictional 4-digit bank code used in generated IBANs
 * @param ibanBranchCode fictional 4-digit branch code used in generated IBANs
 */
@ConfigurationProperties("neobank.accounts")
public record AccountProperties(String mainCurrency, String ibanBankCode, String ibanBranchCode) {

    public AccountProperties {
        if (mainCurrency == null || !mainCurrency.matches("[A-Z]{3}")) {
            throw new IllegalArgumentException("neobank.accounts.main-currency must be an ISO 4217 code");
        }
        // Fails at startup, not at the first approval.
        Iban.portuguese(ibanBankCode, ibanBranchCode, 0);
    }
}
