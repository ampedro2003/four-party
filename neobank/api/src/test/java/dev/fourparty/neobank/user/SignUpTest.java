package dev.fourparty.neobank.user;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.neobank.ApiClient;
import dev.fourparty.neobank.IntegrationTest;
import dev.fourparty.neobank.TestUsers;
import java.net.http.HttpResponse;
import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;

/** {@code POST /v1/users}. Every response is also checked against the spec by {@link ApiClient}. */
@IntegrationTest
class SignUpTest {

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    ApiClient api;

    @BeforeEach
    void setUp() {
        api = new ApiClient(port);
    }

    @Test
    void createsAPendingUserWithALowercasedEmail() {
        String email = TestUsers.uniqueEmail();

        HttpResponse<String> response = signUp(UUID.randomUUID().toString(), email.toUpperCase(java.util.Locale.ROOT));

        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(response.headers().firstValue("Idempotent-Replayed")).isEmpty();
        JsonNode user = ApiClient.json(response);
        assertThat(user.get("id").asString()).startsWith("usr_");
        assertThat(user.get("email").asString()).isEqualTo(email);
        assertThat(user.get("status").asString()).isEqualTo("PENDING_VERIFICATION");
        assertThat(user.has("verifiedAt")).isFalse(); // absent, not null
        assertThat(user.get("createdAt").asString()).matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z");
    }

    @Test
    void storesABcryptHashNeverThePassword() {
        String email = TestUsers.uniqueEmail();
        signUp(UUID.randomUUID().toString(), email);

        String hash = jdbc.queryForObject("SELECT password_hash FROM users WHERE email = ?", String.class, email);

        assertThat(hash).startsWith("$2a$").doesNotContain(TestUsers.PASSWORD);
    }

    @Test
    void refusesAnEmailThatIsAlreadyRegisteredWhateverItsCase() {
        String email = TestUsers.uniqueEmail();
        signUp(UUID.randomUUID().toString(), email);

        HttpResponse<String> second = signUp(UUID.randomUUID().toString(), email.toUpperCase(java.util.Locale.ROOT));

        assertThat(second.statusCode()).isEqualTo(409);
        assertThat(ApiClient.json(second).get("code").asString()).isEqualTo("EMAIL_ALREADY_REGISTERED");
    }

    @Test
    void listsEveryInvalidField() {
        HttpResponse<String> response = api.post("/v1/users")
                .idempotencyKey(UUID.randomUUID().toString())
                .body("""
                        {"email": "not-an-email", "password": "short", "firstName": "", "lastName": "Silva",
                         "dateOfBirth": "2999-01-01"}
                        """)
                .send();

        assertThat(response.statusCode()).isEqualTo(400);
        JsonNode problem = ApiClient.json(response);
        assertThat(problem.get("code").asString()).isEqualTo("VALIDATION_FAILED");
        assertThat(problem.get("errors").valueStream().map(e -> e.get("field").asString()))
                .containsExactly("dateOfBirth", "email", "firstName", "password");
    }

    @Test
    void refusesAPasswordLongerThan72BytesEvenIfUnder72Characters() {
        String password = "é".repeat(40); // 40 characters, 80 bytes in UTF-8
        HttpResponse<String> response = api.post("/v1/users")
                .idempotencyKey(UUID.randomUUID().toString())
                .body("""
                        {"email": "%s", "password": "%s", "firstName": "Ana", "lastName": "Silva",
                         "dateOfBirth": "1990-01-01"}
                        """.formatted(TestUsers.uniqueEmail(), password))
                .send();

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(ApiClient.json(response).get("errors").get(0).get("field").asString())
                .isEqualTo("password");
    }

    @Test
    void refusesMalformedJson() {
        HttpResponse<String> response = api.post("/v1/users")
                .idempotencyKey(UUID.randomUUID().toString())
                .body("{\"email\": ")
                .send();

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(ApiClient.json(response).get("code").asString()).isEqualTo("MALFORMED_REQUEST");
    }

    @Test
    void requiresAnIdempotencyKey() {
        HttpResponse<String> response = api.post("/v1/users")
                .body(TestUsers.signUpBody(TestUsers.uniqueEmail(), "Silva", LocalDate.of(1990, 1, 1)))
                .send();

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(ApiClient.json(response).get("code").asString()).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
    }

    @Test
    void replaysTheStoredResponseForTheSameKeyAndCreatesOneUser() {
        String key = UUID.randomUUID().toString();
        String email = TestUsers.uniqueEmail();

        HttpResponse<String> first = signUp(key, email);
        HttpResponse<String> retry = signUp(key, email);

        assertThat(retry.statusCode()).isEqualTo(201);
        assertThat(retry.headers().firstValue("Idempotent-Replayed")).hasValue("true");
        assertThat(ApiClient.json(retry)).isEqualTo(ApiClient.json(first));
        assertThat(countUsers(email)).isEqualTo(1);
    }

    @Test
    void refusesTheSameKeyForADifferentRequest() {
        String key = UUID.randomUUID().toString();
        signUp(key, TestUsers.uniqueEmail());

        HttpResponse<String> reused = signUp(key, TestUsers.uniqueEmail());

        assertThat(reused.statusCode()).isEqualTo(422);
        assertThat(ApiClient.json(reused).get("code").asString()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
    }

    @Test
    void doesNotStoreAFailedAttemptSoARetryRunsAgain() {
        String email = TestUsers.uniqueEmail();
        signUp(UUID.randomUUID().toString(), email);
        String key = UUID.randomUUID().toString();

        HttpResponse<String> conflict = signUp(key, email);
        Integer storedKeys = jdbc.queryForObject(
                "SELECT count(*) FROM idempotency_keys WHERE user_id IS NULL AND idempotency_key = ?",
                Integer.class,
                key);

        assertThat(conflict.statusCode()).isEqualTo(409);
        assertThat(storedKeys).isZero(); // rolled back together with the failed insert
    }

    @Test
    void ignoresAStaleBearerTokenOnThisPublicEndpoint() {
        HttpResponse<String> response = api.post("/v1/users")
                .idempotencyKey(UUID.randomUUID().toString())
                .bearer("not.a.valid-token")
                .body(TestUsers.signUpBody(TestUsers.uniqueEmail(), "Silva", LocalDate.of(1990, 5, 17)))
                .send();

        assertThat(response.statusCode()).isEqualTo(201);
    }

    @Test
    void refusesANonJsonBody() {
        HttpResponse<String> response = api.post("/v1/users")
                .idempotencyKey(UUID.randomUUID().toString())
                .header("Content-Type", "text/plain")
                .send();

        assertThat(response.statusCode()).isEqualTo(415);
        assertThat(ApiClient.json(response).get("code").asString()).isEqualTo("UNSUPPORTED_MEDIA_TYPE");
    }

    private HttpResponse<String> signUp(String key, String email) {
        return api.post("/v1/users")
                .idempotencyKey(key)
                .body(TestUsers.signUpBody(email, "Silva", LocalDate.of(1990, 5, 17)))
                .send();
    }

    private int countUsers(String email) {
        Integer count = jdbc.queryForObject("SELECT count(*) FROM users WHERE email = ?", Integer.class, email);
        return count == null ? 0 : count;
    }
}
