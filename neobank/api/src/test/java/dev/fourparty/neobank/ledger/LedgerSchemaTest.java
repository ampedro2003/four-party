package dev.fourparty.neobank.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.fourparty.neobank.ApiClient;
import dev.fourparty.neobank.IntegrationTest;
import dev.fourparty.neobank.TestUsers;
import dev.fourparty.neobank.web.PublicId;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The guarantees the database gives on its own (ADR 0009), with no Java in between: plain SQL that a
 * buggy service, a migration or a person with a SQL console could run, and Postgres refusing it.
 */
@IntegrationTest
class LedgerSchemaTest {

    @LocalServerPort
    int port;

    @Autowired
    TestUsers users;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    LedgerRepository ledger;

    @Autowired
    PlatformTransactionManager transactionManager;

    UUID account;
    UUID funding;
    UUID existingTransaction;

    @BeforeEach
    void setUp() {
        ApiClient api = new ApiClient(port);
        TestUsers.CreatedUser user = users.active(api);
        String accountId = TestUsers.mainAccountId(api, user);
        account = PublicId.decode(PublicId.ACCOUNT, accountId).orElseThrow();
        funding = ledger.findInternalAccount("FUNDING_EUR").orElseThrow();
        String txn = ApiClient.json(TestUsers.topUp(
                        api, user, accountId, 300, UUID.randomUUID().toString()))
                .get("id")
                .asString();
        existingTransaction = PublicId.decode(PublicId.TRANSACTION, txn).orElseThrow();
    }

    @Test
    void entriesCannotBeEditedOrDeleted() {
        assertThatThrownBy(() -> jdbc.update(
                        "UPDATE ledger_entries SET amount_minor = 1 WHERE transaction_id = ?", existingTransaction))
                .hasMessageContaining("append-only");
        assertThatThrownBy(
                        () -> jdbc.update("DELETE FROM ledger_entries WHERE transaction_id = ?", existingTransaction))
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.update("TRUNCATE ledger_entries CASCADE")).hasMessageContaining("append-only");
    }

    @Test
    void transactionsCannotBeEditedOrDeleted() {
        assertThatThrownBy(() -> jdbc.update(
                        "UPDATE ledger_transactions SET description = 'x' WHERE id = ?", existingTransaction))
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.update("DELETE FROM ledger_transactions WHERE id = ?", existingTransaction))
                .hasMessageContaining("append-only");
    }

    @Test
    void transferRowsAreCheckedAndAppendOnly() {
        UUID other = PublicId.decode(
                        PublicId.ACCOUNT,
                        TestUsers.mainAccountId(new ApiClient(port), users.active(new ApiClient(port))))
                .orElseThrow();
        String insert =
                "INSERT INTO transfers (transaction_id, from_account_id, to_account_id, note) VALUES (?, ?, ?, ?)";

        assertThatThrownBy(() -> jdbc.update(insert, existingTransaction, account, other, ""))
                .hasMessageContaining("transfers_note_length");
        assertThatThrownBy(() -> jdbc.update(insert, existingTransaction, account, other, "x".repeat(141)))
                .hasMessageContaining("transfers_note_length");
        assertThatThrownBy(() -> jdbc.update(insert, existingTransaction, account, account, null))
                .hasMessageContaining("transfers_not_to_same_account");
        assertThatThrownBy(() -> jdbc.update("TRUNCATE transfers")).hasMessageContaining("append-only");
    }

    @Test
    void anUnbalancedTransactionCannotCommit() {
        // Each statement is fine on its own; the deferred trigger refuses the transaction at COMMIT.
        assertThatThrownBy(() -> inOneTransaction(() -> {
                    UUID txn = newHeader();
                    entry(txn, account, 100);
                    entry(txn, funding, -99);
                }))
                .hasMessageContaining("does not sum to zero");
    }

    @Test
    void aTransactionWithOneEntryOrNoneCannotCommit() {
        assertThatThrownBy(() -> inOneTransaction(() -> entry(newHeader(), account, 100)))
                .hasMessageContaining("at least 2 are required");
        assertThatThrownBy(() -> inOneTransaction(this::newHeader)).hasMessageContaining("at least 2 are required");
    }

    @Test
    void aBalancedTransactionCommits() {
        // The positive twin: proves the tests above fail for the reason they claim. (Raw entries bypass the
        // cached balance, so this account's invariant 1 is restored with the matching update.)
        int before = count();
        inOneTransaction(() -> {
            UUID txn = newHeader();
            entry(txn, account, 100);
            entry(txn, funding, -100);
            jdbc.update("UPDATE accounts SET balance_minor = balance_minor + 100 WHERE id = ?", account);
        });

        assertThat(count()).isEqualTo(before + 2);
    }

    @Test
    void anEntryCannotBeInADifferentCurrencyFromItsAccount() {
        assertThatThrownBy(() -> inOneTransaction(() -> {
                    UUID txn = newHeader();
                    jdbc.update(
                            "INSERT INTO ledger_entries (transaction_id, account_id, amount_minor, currency)"
                                    + " VALUES (?, ?, 100, 'USD')",
                            txn,
                            account);
                }))
                .hasMessageContaining("ledger_entries_account_currency");
    }

    @Test
    void anEntryCannotBeZero() {
        assertThatThrownBy(() -> inOneTransaction(() -> entry(newHeader(), account, 0)))
                .hasMessageContaining("ledger_entries_amount_not_zero");
    }

    @Test
    void aCommittedTransactionCannotGetMoreEntriesEvenBalancedOnes() {
        // Balanced on its own, so the zero-sum trigger alone would let it through: an edit in disguise.
        assertThatThrownBy(() -> inOneTransaction(() -> {
                    entry(existingTransaction, account, 500);
                    entry(existingTransaction, funding, -500);
                }))
                .hasMessageContaining("already committed");
    }

    private UUID newHeader() {
        return jdbc.queryForObject(
                "INSERT INTO ledger_transactions (type, description) VALUES ('TOP_UP', 'test') RETURNING id",
                UUID.class);
    }

    private void entry(UUID txn, UUID accountId, long amount) {
        jdbc.update(
                "INSERT INTO ledger_entries (transaction_id, account_id, amount_minor, currency) VALUES (?, ?, ?, 'EUR')",
                txn,
                accountId,
                amount);
    }

    private int count() {
        Integer count = jdbc.queryForObject("SELECT count(*) FROM ledger_entries", Integer.class);
        return count == null ? 0 : count;
    }

    private void inOneTransaction(Runnable work) {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> work.run());
    }
}
