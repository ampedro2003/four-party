package dev.fourparty.neobank.user;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.neobank.ApiClient;
import dev.fourparty.neobank.IntegrationTest;
import dev.fourparty.neobank.TestUsers;
import java.net.http.HttpResponse;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/** {@code GET /v1/users/me} and {@code POST /v1/users/me/close}. */
@IntegrationTest
class CloseUserTest {

    @LocalServerPort
    int port;

    @Autowired
    TestUsers users;

    @Autowired
    UserRepository userRepository;

    @Autowired
    VerificationJob verification;

    @Autowired
    org.springframework.jdbc.core.JdbcTemplate jdbc;

    ApiClient api;

    /** Guarded updates are repository writes: like in production, they need a transaction. */
    TransactionTemplate inTransaction;

    @Autowired
    void setTransactionManager(PlatformTransactionManager transactionManager) {
        inTransaction = new TransactionTemplate(transactionManager);
    }

    @BeforeEach
    void setUp() {
        api = new ApiClient(port);
    }

    @Test
    void showsMyProfile() {
        TestUsers.CreatedUser user = users.active(api);

        JsonNode me =
                ApiClient.json(api.get("/v1/users/me").bearer(user.token()).send());

        assertThat(me.get("id").asString()).isEqualTo(user.publicId());
        assertThat(me.get("status").asString()).isEqualTo("ACTIVE");
        assertThat(me.has("verifiedAt")).isTrue();
        assertThat(me.has("closedAt")).isFalse();
    }

    @Test
    void closesAnActiveUser() {
        TestUsers.CreatedUser user = users.active(api);

        HttpResponse<String> response = close(user.token(), UUID.randomUUID().toString());

        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode closed = ApiClient.json(response);
        assertThat(closed.get("status").asString()).isEqualTo("CLOSED");
        assertThat(closed.has("closedAt")).isTrue();
    }

    @Test
    void closesAPendingUserAndTheIdentityCheckThenLeavesThemAlone() {
        TestUsers.CreatedUser user = users.pending(api);

        assertThat(close(user.token(), UUID.randomUUID().toString()).statusCode())
                .isEqualTo(200);

        // The verification job's guarded update finds the user no longer pending: no resurrection.
        assertThat(verification.decide(user.id())).isEqualTo(VerificationJob.Outcome.SKIPPED);
        assertThat(userRepository.findStatusById(user.id())).hasValue(UserStatus.CLOSED);
    }

    @Test
    void closesARejectedUser() {
        TestUsers.CreatedUser user = users.rejected(api);

        assertThat(close(user.token(), UUID.randomUUID().toString()).statusCode())
                .isEqualTo(200);
    }

    @Test
    void aClosedUserCanNoLongerUseTheirTokenOrLogIn() {
        TestUsers.CreatedUser user = users.active(api);
        close(user.token(), UUID.randomUUID().toString());

        HttpResponse<String> me = api.get("/v1/users/me").bearer(user.token()).send();
        HttpResponse<String> login = api.post("/v1/sessions")
                .body("{\"email\": \"%s\", \"password\": \"%s\"}".formatted(user.email(), TestUsers.PASSWORD))
                .send();

        assertThat(ApiClient.json(me).get("code").asString()).isEqualTo("USER_CLOSED");
        assertThat(ApiClient.json(login).get("code").asString()).isEqualTo("USER_CLOSED");
    }

    @Test
    void aRetryAfterASuccessfulCloseGetsUserClosedInsteadOfAReplay() {
        // The documented exception to replay (spec, info.description): the auth check runs first.
        TestUsers.CreatedUser user = users.active(api);
        String key = UUID.randomUUID().toString();
        close(user.token(), key);

        HttpResponse<String> retry = close(user.token(), key);

        assertThat(retry.statusCode()).isEqualTo(401);
        assertThat(ApiClient.json(retry).get("code").asString()).isEqualTo("USER_CLOSED");
    }

    @Test
    void requiresAnIdempotencyKey() {
        TestUsers.CreatedUser user = users.active(api);

        HttpResponse<String> response =
                api.post("/v1/users/me/close").bearer(user.token()).send();

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(ApiClient.json(response).get("code").asString()).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
    }

    @Test
    void aBlockedUserIsRefusedBeforeReachingClose() {
        TestUsers.CreatedUser user = users.active(api);
        users.block(user.id());

        HttpResponse<String> response = close(user.token(), UUID.randomUUID().toString());

        assertThat(ApiClient.json(response).get("code").asString()).isEqualTo("USER_BLOCKED");
        assertThat(userRepository.findStatusById(user.id())).hasValue(UserStatus.BLOCKED);
    }

    @Test
    void theGuardedUpdateNeverOverwritesABlock() {
        // The race the 409 exists for: blocked after authentication, before the close update.
        TestUsers.CreatedUser user = users.active(api);
        users.block(user.id());

        Integer updated = inTransaction.execute(status -> userRepository.close(user.id(), java.time.Instant.now()));

        assertThat(updated).isZero();
        assertThat(userRepository.findStatusById(user.id())).hasValue(UserStatus.BLOCKED);
    }

    @Test
    void refusesAKeyAlreadyUsedForADifferentRequestByTheSameUser() {
        // This user already used the key for another request (a stored row with a different hash; N1 has
        // no second authenticated POST yet to produce one through the API).
        TestUsers.CreatedUser user = users.active(api);
        String key = UUID.randomUUID().toString();
        jdbc.update(
                "INSERT INTO idempotency_keys (user_id, idempotency_key, request_hash, response_status, response_body)"
                        + " VALUES (?, ?, 'hash-of-another-request', 200, '{}')",
                user.id(),
                key);

        HttpResponse<String> response = close(user.token(), key);

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(ApiClient.json(response).get("code").asString()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        assertThat(userRepository.findStatusById(user.id())).hasValue(UserStatus.ACTIVE);
    }

    private HttpResponse<String> close(String token, String key) {
        return api.post("/v1/users/me/close").bearer(token).idempotencyKey(key).send();
    }
}
