package dev.fourparty.neobank.idempotency;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.neobank.ApiClient;
import dev.fourparty.neobank.IntegrationTest;
import dev.fourparty.neobank.TestUsers;
import java.net.http.HttpResponse;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The case idempotency exists for: the same request arriving several times <b>at the same moment</b>
 * (a client that timed out and retried while the first attempt was still running). Exactly one must
 * take effect; the others wait on the unique index and replay its response (ADR 0011).
 */
@IntegrationTest
class ConcurrentIdempotencyTest {

    private static final int PARALLEL_REQUESTS = 8;

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void parallelDuplicatesCreateExactlyOneUserAndAllGetTheSameResponse() throws Exception {
        ApiClient api = new ApiClient(port);
        String key = UUID.randomUUID().toString();
        String email = TestUsers.uniqueEmail();
        String body = TestUsers.signUpBody(email, "Silva", LocalDate.of(1990, 5, 17));
        CountDownLatch start = new CountDownLatch(1);

        List<HttpResponse<String>> responses = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(PARALLEL_REQUESTS)) {
            List<Future<HttpResponse<String>>> futures = new ArrayList<>();
            for (int i = 0; i < PARALLEL_REQUESTS; i++) {
                futures.add(pool.submit(() -> {
                    start.await(); // release all threads together to maximise overlap
                    return api.post("/v1/users").idempotencyKey(key).body(body).send();
                }));
            }
            start.countDown();
            for (Future<HttpResponse<String>> future : futures) {
                responses.add(future.get());
            }
        }

        assertThat(responses)
                .allSatisfy(response -> assertThat(response.statusCode()).isEqualTo(201));
        assertThat(responses.stream()
                        .map(r -> ApiClient.json(r).get("id").asString())
                        .distinct())
                .hasSize(1);
        long replays = responses.stream()
                .filter(r -> r.headers().firstValue("Idempotent-Replayed").isPresent())
                .count();
        assertThat(replays).isEqualTo(PARALLEL_REQUESTS - 1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM users WHERE email = ?", Integer.class, email))
                .isEqualTo(1);
    }

    @Test
    void parallelSignupsWithDifferentKeysButTheSameEmailCreateOneUser() throws Exception {
        ApiClient api = new ApiClient(port);
        String email = TestUsers.uniqueEmail();
        String body = TestUsers.signUpBody(email, "Silva", LocalDate.of(1990, 5, 17));
        CountDownLatch start = new CountDownLatch(1);

        List<Integer> statuses = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(PARALLEL_REQUESTS)) {
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < PARALLEL_REQUESTS; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return api.post("/v1/users")
                            .idempotencyKey(UUID.randomUUID().toString())
                            .body(body)
                            .send()
                            .statusCode();
                }));
            }
            start.countDown();
            for (Future<Integer> future : futures) {
                statuses.add(future.get());
            }
        }

        // The unique constraint, not a "does it exist?" check, decides: one 201, the rest 409.
        assertThat(statuses).containsOnlyOnce(201);
        assertThat(statuses.stream().filter(s -> s == 409)).hasSize(PARALLEL_REQUESTS - 1);
    }
}
