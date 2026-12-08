package dev.fourparty.neobank.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.neobank.ApiClient;
import dev.fourparty.neobank.IntegrationTest;
import dev.fourparty.neobank.TestUsers;
import dev.fourparty.neobank.web.PublicId;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Each invariant must catch deliberately corrupted data, or it could be silently returning "all good"
 * forever. The database's own guarantees (triggers, constraints) make most corruption impossible, so
 * each test switches them off inside one transaction ({@code session_replication_role = replica}
 * disables triggers and foreign keys for that session), corrupts, runs the query, and rolls back. DDL and
 * data changes are transactional in Postgres, so nothing leaks into other tests.
 */
@IntegrationTest
class LedgerInvariantsTest {

    @LocalServerPort
    int port;

    @Autowired
    TestUsers users;

    @Autowired
    LedgerInvariants invariants;

    @Autowired
    LedgerRepository ledger;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    PlatformTransactionManager transactionManager;

    UUID account;
    UUID funding;

    @BeforeEach
    void setUp() {
        ApiClient api = new ApiClient(port);
        TestUsers.CreatedUser user = users.active(api);
        String accountId = TestUsers.mainAccountId(api, user);
        TestUsers.topUp(api, user, accountId, 1_000, UUID.randomUUID().toString());
        account = PublicId.decode(PublicId.ACCOUNT, accountId).orElseThrow();
        funding = ledger.findInternalAccount("FUNDING_EUR").orElseThrow();
    }

    @Test
    void allInvariantsHoldOnRealData() {
        assertThat(invariants.balancesNotMatchingEntries()).isEmpty();
        assertThat(invariants.unbalancedTransactions()).isEmpty();
        assertThat(invariants.entriesInTheWrongCurrency()).isEmpty();
        assertThat(invariants.transfersNotMatchingEntries()).isEmpty();
    }

    @Test
    void moneyIsNeverCreatedTheFundingAccountMirrorsAllCustomerMoney() {
        // Every transaction sums to zero, so all entries together sum to zero: what customers hold is
        // exactly what the bank's internal accounts together are short (funding, in transit, card
        // holds, ...). One statement, so one snapshot: background jobs (withdrawals, verification)
        // post transactions while tests run, and two separate queries could see different moments.
        // Per currency (N7): an exchange moves money between currencies only through the bank's FX
        // positions, which are internal accounts, so each currency balances on its own.
        java.util.List<String> unbalanced = jdbc.queryForList("""
                SELECT currency FROM (
                    SELECT currency, balance_minor AS amount FROM accounts WHERE kind = 'CUSTOMER'
                    UNION ALL
                    SELECT e.currency, e.amount_minor FROM ledger_entries e
                    JOIN accounts a ON a.id = e.account_id WHERE a.kind = 'INTERNAL') money
                GROUP BY currency HAVING sum(amount) <> 0
                """, String.class);

        assertThat(unbalanced).isEmpty();
    }

    @Test
    void invariant1CatchesACachedBalanceThatDriftedFromTheEntries() {
        corruptAndCheck(
                jdbc -> jdbc.update("UPDATE accounts SET balance_minor = balance_minor + 1 WHERE id = ?", account),
                () -> assertThat(invariants.balancesNotMatchingEntries()).contains(account));
    }

    @Test
    void invariant2CatchesAnUnbalancedTransaction() {
        corruptAndCheck(
                jdbc -> {
                    UUID txn = jdbc.queryForObject(
                            "INSERT INTO ledger_transactions (type, description) VALUES ('TOP_UP', 'bad') RETURNING id",
                            UUID.class);
                    jdbc.update(
                            "INSERT INTO ledger_entries (transaction_id, account_id, amount_minor, currency)"
                                    + " VALUES (?, ?, 5, 'EUR'), (?, ?, -4, 'EUR')",
                            txn,
                            account,
                            txn,
                            funding);
                    jdbc.update("SET LOCAL neobank.test_txn = '" + txn + "'");
                },
                () -> {
                    UUID txn = UUID.fromString(
                            jdbc.queryForObject("SELECT current_setting('neobank.test_txn')", String.class));
                    assertThat(invariants.unbalancedTransactions()).contains(txn);
                });
    }

    @Test
    void invariant3CatchesAnEntryInTheWrongCurrency() {
        corruptAndCheck(
                jdbc -> jdbc.update(
                        "UPDATE ledger_entries SET currency = 'USD' WHERE id = (SELECT id FROM ledger_entries WHERE account_id = ? LIMIT 1)",
                        account),
                () -> assertThat(invariants.entriesInTheWrongCurrency()).isNotEmpty());
    }

    @Test
    void invariant4ReportsANegativeBalance() {
        corruptAndCheck(
                jdbc -> jdbc.update("UPDATE accounts SET balance_minor = -1 WHERE id = ?", account),
                () -> assertThat(invariants.negativeCustomerBalances()).contains(account));
    }

    @Test
    void invariant5CatchesATransferWhoseRecordDisagreesWithItsMoney() {
        UUID txn = aTransfer();
        assertThat(invariants.transfersNotMatchingEntries()).doesNotContain(txn);

        corruptAndCheck(
                jdbc -> jdbc.update("DELETE FROM transfers WHERE transaction_id = ?", txn),
                () -> assertThat(invariants.transfersNotMatchingEntries()).contains(txn));
        corruptAndCheck(
                jdbc -> jdbc.update(
                        "UPDATE transfers SET from_account_id = to_account_id, to_account_id = from_account_id"
                                + " WHERE transaction_id = ?",
                        txn),
                () -> assertThat(invariants.transfersNotMatchingEntries()).contains(txn));
    }

    /** A real transfer of 300 from the setUp account to a new user; returns its ledger transaction id. */
    private UUID aTransfer() {
        ApiClient api = new ApiClient(port);
        TestUsers.CreatedUser recipient = users.active(api);
        String owner = jdbc.queryForObject("SELECT user_id FROM accounts WHERE id = ?", String.class, account);
        String token = TestUsers.logIn(
                api, jdbc.queryForObject("SELECT email FROM users WHERE id = ?::uuid", String.class, owner));
        var response = api.post("/v1/transfers")
                .bearer(token)
                .idempotencyKey(UUID.randomUUID().toString())
                .body(TransferTest.body(PublicId.encode(PublicId.ACCOUNT, account), recipient.publicId(), 300, null))
                .send();
        assertThat(response.statusCode()).isEqualTo(201);
        return PublicId.decode(
                        PublicId.TRANSACTION, ApiClient.json(response).get("id").asString())
                .orElseThrow();
    }

    /** Corrupts with the database's guarantees off, checks, and always rolls back. */
    private void corruptAndCheck(Consumer<JdbcTemplate> corrupt, Runnable check) {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            jdbc.execute("SET LOCAL session_replication_role = replica"); // triggers and FKs off, this txn only
            corrupt.accept(jdbc);
            check.run();
            status.setRollbackOnly();
        });
        assertThat(invariants.balancesNotMatchingEntries()).as("rolled back").isEmpty();
    }
}
