package dev.fourparty.neobank.account;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.neobank.ApiClient;
import dev.fourparty.neobank.IntegrationTest;
import dev.fourparty.neobank.TestUsers;
import dev.fourparty.neobank.user.VerificationJob;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.RepeatedTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The identity check approving a user (user row, then a new account) at the same moment the user closes
 * themselves (user row, then their accounts). Both lock the user row first, so they serialize instead of
 * deadlocking, and every outcome must be consistent: never a CLOSED user with an open account, never two
 * accounts. Repeated because the interleaving differs from run to run.
 */
@IntegrationTest
class ApprovalVersusCloseTest {

    @LocalServerPort
    int port;

    @Autowired
    TestUsers users;

    @Autowired
    VerificationJob verification;

    @Autowired
    JdbcTemplate jdbc;

    @RepeatedTest(10)
    void approvalAndCloseAtTheSameMomentLeaveAConsistentState() throws Exception {
        ApiClient api = new ApiClient(port);
        TestUsers.CreatedUser user = users.pending(api);
        CountDownLatch start = new CountDownLatch(1);

        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<VerificationJob.Outcome> approval = pool.submit(() -> {
                start.await();
                return verification.decide(user.id());
            });
            Future<HttpResponse<String>> close = pool.submit(() -> {
                start.await();
                return api.post("/v1/users/me/close")
                        .bearer(user.token())
                        .idempotencyKey(UUID.randomUUID().toString())
                        .send();
            });
            start.countDown();

            assertThat(approval.get()).isIn(VerificationJob.Outcome.APPROVED, VerificationJob.Outcome.SKIPPED);
            assertThat(close.get().statusCode()).isEqualTo(200); // close always wins in the end
        }

        String userStatus = jdbc.queryForObject("SELECT status FROM users WHERE id = ?", String.class, user.id());
        List<Map<String, Object>> accounts =
                jdbc.queryForList("SELECT status FROM accounts WHERE user_id = ?", user.id());
        assertThat(userStatus).isEqualTo("CLOSED");
        assertThat(accounts).hasSizeLessThanOrEqualTo(1); // approved first → one account, else none
        assertThat(accounts)
                .allSatisfy(account -> assertThat(account.get("status")).isEqualTo("CLOSED"));
    }
}
