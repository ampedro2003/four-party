package dev.fourparty.neobank.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.neobank.ApiClient;
import dev.fourparty.neobank.IntegrationTest;
import dev.fourparty.neobank.TestUsers;
import dev.fourparty.neobank.web.PublicId;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Money under concurrency (ADR 0011), the cases ledger-core measured: many writers on one balance, the
 * same request arriving many times at once, and a top-up racing the account being closed.
 */
@IntegrationTest
class LedgerConcurrencyTest {

    @LocalServerPort
    int port;

    @Autowired
    TestUsers users;

    @Autowired
    LedgerInvariants invariants;

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void parallelTopUpsToOneAccountLoseNothing() throws Exception {
        ApiClient api = new ApiClient(port);
        TestUsers.CreatedUser user = users.active(api);
        String accountId = TestUsers.mainAccountId(api, user);
        int threads = 16;
        int perThread = 10;

        List<Callable<Integer>> work = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            int thread = t;
            work.add(() -> {
                int ok = 0;
                for (int i = 0; i < perThread; i++) {
                    long amount = 100L + thread; // different per thread, so a lost update shows in the sum
                    if (TestUsers.topUp(
                                            api,
                                            user,
                                            accountId,
                                            amount,
                                            UUID.randomUUID().toString())
                                    .statusCode()
                            == 201) {
                        ok++;
                    }
                }
                return ok;
            });
        }
        int succeeded = runTogether(work).stream().mapToInt(Integer::intValue).sum();

        long expected = 0;
        for (int t = 0; t < threads; t++) {
            expected += (100L + t) * perThread;
        }
        assertThat(succeeded).isEqualTo((long) threads * perThread);
        assertThat(TestUsers.balance(api, user, accountId)).isEqualTo(expected);
        assertThat(invariants.balancesNotMatchingEntries()).isEmpty();
        assertThat(invariants.unbalancedTransactions()).isEmpty();
    }

    @Test
    void parallelDuplicatesOfOneTopUpMoveMoneyOnce() throws Exception {
        ApiClient api = new ApiClient(port);
        TestUsers.CreatedUser user = users.active(api);
        String accountId = TestUsers.mainAccountId(api, user);
        String key = UUID.randomUUID().toString();

        List<Callable<HttpResponse<String>>> work = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            work.add(() -> TestUsers.topUp(api, user, accountId, 4_200, key));
        }
        List<HttpResponse<String>> responses = runTogether(work);

        assertThat(responses).allSatisfy(r -> assertThat(r.statusCode()).isEqualTo(201));
        assertThat(responses.stream()
                        .map(r -> ApiClient.json(r).get("id").asString())
                        .distinct())
                .hasSize(1);
        assertThat(TestUsers.balance(api, user, accountId)).isEqualTo(4_200);
        UUID account = PublicId.decode(PublicId.ACCOUNT, accountId).orElseThrow();
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM ledger_entries WHERE account_id = ?", Integer.class, account))
                .isEqualTo(1);
    }

    /**
     * Close checks "balance = 0" inside its UPDATE; the top-up checks "status = ACTIVE" inside its own.
     * Whichever commits first, the other's condition is re-checked against it, so the end state is
     * always one of exactly two: closed and empty, or open with the money.
     */
    @RepeatedTest(10)
    void aTopUpRacingTheCloseNeverLeavesMoneyInAClosedAccount() throws Exception {
        ApiClient api = new ApiClient(port);
        TestUsers.CreatedUser user = users.active(api);
        String accountId = TestUsers.mainAccountId(api, user);

        List<Callable<HttpResponse<String>>> work = List.of(
                () -> TestUsers.topUp(
                        api, user, accountId, 100, UUID.randomUUID().toString()),
                () -> api.post("/v1/users/me/close")
                        .bearer(user.token())
                        .idempotencyKey(UUID.randomUUID().toString())
                        .send());
        List<HttpResponse<String>> responses = runTogether(work);
        int topUp = responses.get(0).statusCode();
        int close = responses.get(1).statusCode();

        UUID account = PublicId.decode(PublicId.ACCOUNT, accountId).orElseThrow();
        String status = jdbc.queryForObject("SELECT status FROM accounts WHERE id = ?", String.class, account);
        Long balance = jdbc.queryForObject("SELECT balance_minor FROM accounts WHERE id = ?", Long.class, account);
        if ("CLOSED".equals(status)) {
            assertThat(close).isEqualTo(200);
            assertThat(topUp).isIn(409, 401); // account closed, or the user already CLOSED at the auth check
            assertThat(balance).isZero();
        } else {
            assertThat(topUp).isEqualTo(201);
            assertThat(close).isEqualTo(422); // BALANCE_NOT_ZERO
            assertThat(balance).isEqualTo(100);
        }
        assertThat(invariants.balancesNotMatchingEntries()).isEmpty();
    }

    private static <T> List<T> runTogether(List<Callable<T>> work) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        List<T> results = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(work.size())) {
            List<Future<T>> futures = new ArrayList<>();
            for (Callable<T> task : work) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return task.call();
                }));
            }
            start.countDown();
            for (Future<T> future : futures) {
                results.add(future.get());
            }
        }
        return results;
    }
}
