package dev.fourparty.neobank.account;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.fourparty.neobank.ApiClient;
import dev.fourparty.neobank.IntegrationTest;
import dev.fourparty.neobank.TestUsers;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

/** What the accounts table refuses on its own, whatever the Java code does. */
@IntegrationTest
class AccountsSchemaTest {

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    TestUsers users;

    @Test
    void refusesASecondAccountInTheSameCurrencyForAUser() {
        UUID userId = users.active(new ApiClient(port)).id();

        assertThatThrownBy(() -> jdbc.update(
                        "INSERT INTO accounts (kind, user_id, currency, status) VALUES ('CUSTOMER', ?, 'EUR', 'ACTIVE')",
                        userId))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("accounts_one_per_user_and_currency");
    }

    @Test
    void refusesACustomerAccountWithoutAUserOrWithAnInternalCode() {
        assertThatThrownBy(() -> jdbc.update(
                        "INSERT INTO accounts (kind, currency, status) VALUES ('CUSTOMER', 'EUR', 'ACTIVE')"))
                .hasMessageContaining("accounts_owner_matches_kind");
    }

    @Test
    void refusesAnInternalAccountWithACachedBalance() {
        // The column default is 0, so an internal account must explicitly have NULL (ADR 0009).
        assertThatThrownBy(() -> jdbc.update(
                        "INSERT INTO accounts (kind, internal_code, currency, status)"
                                + " VALUES ('INTERNAL', ?, 'EUR', 'ACTIVE')",
                        "TEST_" + UUID.randomUUID()))
                .hasMessageContaining("accounts_balance_only_for_customers");
        assertThatCode(() -> jdbc.update(
                        "INSERT INTO accounts (kind, internal_code, currency, status, balance_minor)"
                                + " VALUES ('INTERNAL', ?, 'EUR', 'ACTIVE', NULL)",
                        "TEST_" + UUID.randomUUID()))
                .doesNotThrowAnyException();
    }

    @Test
    void refusesAMalformedCurrencyOrIban() {
        UUID userId = users.pending(new ApiClient(port)).id();

        assertThatThrownBy(() -> jdbc.update(
                        "INSERT INTO accounts (kind, user_id, currency, status) VALUES ('CUSTOMER', ?, 'eur', 'ACTIVE')",
                        userId))
                .hasMessageContaining("accounts_currency_format");
        assertThatThrownBy(() -> jdbc.update(
                        "INSERT INTO accounts (kind, user_id, currency, iban, status)"
                                + " VALUES ('CUSTOMER', ?, 'EUR', 'PT12 3456', 'ACTIVE')",
                        userId))
                .hasMessageContaining("accounts_iban_format");
    }

    @Test
    void refusesClosingAnAccountThatHoldsMoney() {
        UUID userId = users.pending(new ApiClient(port)).id();

        assertThatThrownBy(() -> jdbc.update(
                        "INSERT INTO accounts (kind, user_id, currency, status, balance_minor, closed_at)"
                                + " VALUES ('CUSTOMER', ?, 'EUR', 'CLOSED', 100, now())",
                        userId))
                .hasMessageContaining("accounts_closed_only_when_empty");
    }
}
