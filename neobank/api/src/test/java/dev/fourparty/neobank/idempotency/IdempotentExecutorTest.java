package dev.fourparty.neobank.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.fourparty.neobank.ApiClient;
import dev.fourparty.neobank.IntegrationTest;
import dev.fourparty.neobank.TestUsers;
import dev.fourparty.neobank.error.ApiException;
import dev.fourparty.neobank.error.ErrorCode;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** The executor's failure paths, driven directly so the timing can be controlled. */
@IntegrationTest
class IdempotentExecutorTest {

    @LocalServerPort
    int port;

    @Autowired
    IdempotentExecutor executor;

    @Autowired
    PlatformTransactionManager transactionManager;

    @Autowired
    TestUsers users;

    /**
     * The path PR 4's top-up depends on: a duplicate waits on a first attempt that then FAILS. The
     * first attempt's key row rolls back with it, so the waiting duplicate must go ahead and run the
     * operation itself (not replay, not error), and exactly one effect must exist.
     */
    @Test
    void aDuplicateWaitingOnAFailedAttemptRunsTheOperationItself() throws Exception {
        String key = UUID.randomUUID().toString();
        AtomicInteger effects = new AtomicInteger();
        CountDownLatch firstHasClaimedTheKey = new CountDownLatch(1);
        CountDownLatch letFirstFail = new CountDownLatch(1);

        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<IdempotentResponse> first = pool.submit(() -> executor.execute(null, key, "hash", 201, () -> {
                firstHasClaimedTheKey.countDown();
                await(letFirstFail);
                throw new ApiException(ErrorCode.EMAIL_ALREADY_REGISTERED, "simulated business failure");
            }));
            assertThat(firstHasClaimedTheKey.await(10, TimeUnit.SECONDS)).isTrue();

            Future<IdempotentResponse> duplicate = pool.submit(() -> executor.execute(null, key, "hash", 201, () -> {
                effects.incrementAndGet();
                return Map.of("ran", "duplicate");
            }));
            Thread.sleep(300); // the duplicate is now blocked on the unique index inside tryClaim
            assertThat(duplicate.isDone()).isFalse();
            assertThat(effects).hasValue(0);

            letFirstFail.countDown();

            assertThatThrownBy(first::get).hasCauseInstanceOf(ApiException.class);
            IdempotentResponse response = duplicate.get(10, TimeUnit.SECONDS);
            assertThat(response.replayed()).isFalse();
            assertThat(response.status()).isEqualTo(201);
            assertThat(effects).hasValue(1);
        }

        // And it is now stored: a third call replays.
        IdempotentResponse third = executor.execute(null, key, "hash", 201, () -> {
            effects.incrementAndGet();
            return Map.of();
        });
        assertThat(third.replayed()).isTrue();
        assertThat(effects).hasValue(1);
    }

    @Test
    void refusesToJoinACallersTransaction() {
        TransactionTemplate outer = new TransactionTemplate(transactionManager);

        assertThatThrownBy(() -> outer.executeWithoutResult(
                        status -> executor.execute(null, UUID.randomUUID().toString(), "hash", 200, Map::of)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("must not be called inside a transaction");
    }

    @Test
    void keysAreScopedToTheCaller() {
        ApiClient api = new ApiClient(port);
        TestUsers.CreatedUser ana = users.active(api);
        TestUsers.CreatedUser rui = users.active(api);
        String sameKey = UUID.randomUUID().toString();

        HttpResponse<String> anaCloses = api.post("/v1/users/me/close")
                .bearer(ana.token())
                .idempotencyKey(sameKey)
                .send();
        HttpResponse<String> ruiCloses = api.post("/v1/users/me/close")
                .bearer(rui.token())
                .idempotencyKey(sameKey)
                .send();

        assertThat(anaCloses.statusCode()).isEqualTo(200);
        assertThat(ruiCloses.statusCode()).isEqualTo(200);
        assertThat(ruiCloses.headers().firstValue("Idempotent-Replayed")).isEmpty();
        assertThat(ApiClient.json(ruiCloses).get("id").asString()).isEqualTo(rui.publicId());
    }

    @Test
    void parallelClosesWithTheSameKeyCloseOnce() throws Exception {
        ApiClient api = new ApiClient(port);
        TestUsers.CreatedUser user = users.active(api);
        String key = UUID.randomUUID().toString();
        CountDownLatch start = new CountDownLatch(1);
        List<HttpResponse<String>> responses = new ArrayList<>();

        try (ExecutorService pool = Executors.newFixedThreadPool(6)) {
            List<Future<HttpResponse<String>>> futures = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return api.post("/v1/users/me/close")
                            .bearer(user.token())
                            .idempotencyKey(key)
                            .send();
                }));
            }
            start.countDown();
            for (Future<HttpResponse<String>> future : futures) {
                responses.add(future.get());
            }
        }

        // Exactly one request did the close. The others either waited on the key and replayed it (200
        // with Idempotent-Replayed), or arrived after the commit and were stopped by the auth check
        // (401 USER_CLOSED, the documented exception).
        long fresh = responses.stream()
                .filter(r -> r.statusCode() == 200
                        && r.headers().firstValue("Idempotent-Replayed").isEmpty())
                .count();
        assertThat(fresh).isEqualTo(1);
        assertThat(responses).allSatisfy(r -> {
            boolean replay = r.statusCode() == 200;
            boolean closedAlready = r.statusCode() == 401
                    && ApiClient.json(r).get("code").asString().equals("USER_CLOSED");
            assertThat(replay || closedAlready).as(r.body()).isTrue();
        });
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("timed out");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
