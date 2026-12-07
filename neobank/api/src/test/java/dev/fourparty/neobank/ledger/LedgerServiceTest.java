package dev.fourparty.neobank.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.fourparty.neobank.ApiClient;
import dev.fourparty.neobank.IntegrationTest;
import dev.fourparty.neobank.TestUsers;
import dev.fourparty.neobank.error.ApiException;
import dev.fourparty.neobank.error.ErrorCode;
import dev.fourparty.neobank.web.PublicId;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The posting rules of ADR 0010, driven directly: N1's only endpoint is the top-up (a credit), but the
 * ledger is already shaped for voluntary and forced debits, and those paths must be correct now.
 */
@IntegrationTest
class LedgerServiceTest {

    @LocalServerPort
    int port;

    @Autowired
    TestUsers users;

    @Autowired
    LedgerService ledgerService;

    @Autowired
    LedgerRepository ledger;

    @Autowired
    LedgerInvariants invariants;

    @Autowired
    PlatformTransactionManager transactionManager;

    ApiClient api;
    TestUsers.CreatedUser user;
    String accountId;
    UUID account;
    UUID funding;

    @BeforeEach
    void setUp() {
        api = new ApiClient(port);
        user = users.active(api);
        accountId = TestUsers.mainAccountId(api, user);
        account = PublicId.decode(PublicId.ACCOUNT, accountId).orElseThrow();
        funding = ledger.findInternalAccount("FUNDING_EUR").orElseThrow();
        TestUsers.topUp(api, user, accountId, 1_000, UUID.randomUUID().toString());
    }

    @Test
    void aVoluntaryDebitWithinTheBalancePosts() {
        post(Posting.voluntaryDebit(account, 600, "EUR"), Posting.credit(funding, 600, "EUR"));

        assertThat(TestUsers.balance(api, user, accountId)).isEqualTo(400);
    }

    @Test
    void aVoluntaryDebitBeyondTheBalanceIsRefusedAndNothingChanges() {
        assertThatThrownBy(() ->
                        post(Posting.voluntaryDebit(account, 1_001, "EUR"), Posting.credit(funding, 1_001, "EUR")))
                .isInstanceOfSatisfying(
                        ApiException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.INSUFFICIENT_FUNDS));

        assertThat(TestUsers.balance(api, user, accountId)).isEqualTo(1_000);
        assertThat(invariants.balancesNotMatchingEntries()).isEmpty();
    }

    @Test
    void aForcedDebitMayGoNegativeAndIsReported() {
        post(Posting.forcedDebit(account, 1_500, "EUR"), Posting.credit(funding, 1_500, "EUR"));

        assertThat(TestUsers.balance(api, user, accountId)).isEqualTo(-500);
        assertThat(invariants.negativeCustomerBalances()).contains(account);
        assertThat(invariants.balancesNotMatchingEntries()).isEmpty();

        // Put it back: the database is shared, and later classes check that no balance is negative.
        post(Posting.credit(account, 1_500, "EUR"), Posting.forcedDebit(funding, 1_500, "EUR"));
        assertThat(invariants.negativeCustomerBalances()).doesNotContain(account);
    }

    @Test
    void refusesUnbalancedPostingsBeforeTouchingTheDatabase() {
        assertThatThrownBy(() -> post(Posting.credit(account, 100, "EUR"), Posting.forcedDebit(funding, 99, "EUR")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("don't sum to zero");
        assertThatThrownBy(() -> post(Posting.credit(account, 100, "EUR")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at least two");
    }

    @Test
    void refusesSilentCurrencyMixing() {
        assertThatThrownBy(() -> post(Posting.credit(account, 100, "USD"), Posting.forcedDebit(funding, 100, "USD")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("no silent currency mixing");
    }

    @Test
    void refusesToRunOutsideATransaction() {
        // MANDATORY: posting outside a transaction would let the balance and the entries commit apart.
        assertThatThrownBy(() -> ledgerService.post(
                        TransactionType.TOP_UP,
                        "x",
                        List.of(Posting.credit(account, 1, "EUR"), Posting.forcedDebit(funding, 1, "EUR"))))
                .isInstanceOf(org.springframework.transaction.IllegalTransactionStateException.class);
    }

    private void post(Posting... postings) {
        new TransactionTemplate(transactionManager)
                .executeWithoutResult(status -> ledgerService.post(TransactionType.TOP_UP, "test", List.of(postings)));
    }
}
