package dev.fourparty.neobank;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.neobank.user.VerificationJob;
import dev.fourparty.neobank.web.PublicId;
import java.net.http.HttpResponse;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Creates users for tests through the real API. Every user gets a unique email, so tests never depend
 * on each other's data (they share one database).
 */
@Component
public class TestUsers {

    public static final String PASSWORD = "correct horse battery";

    private final VerificationJob verification;
    private final JdbcTemplate jdbc;

    public TestUsers(VerificationJob verification, JdbcTemplate jdbc) {
        this.verification = verification;
        this.jdbc = jdbc;
    }

    public record CreatedUser(UUID id, String publicId, String email, String token) {}

    public static String uniqueEmail() {
        return "user-" + UUID.randomUUID() + "@example.com";
    }

    public static String signUpBody(String email, String lastName, LocalDate dateOfBirth) {
        return """
                {"email": "%s", "password": "%s", "firstName": "Ana", "lastName": "%s", "dateOfBirth": "%s"}
                """.formatted(email, PASSWORD, lastName, dateOfBirth);
    }

    /** Signs up and logs in; the user stays PENDING_VERIFICATION. */
    public CreatedUser pending(ApiClient api) {
        return signUpAndLogIn(api, "Silva", LocalDate.of(1990, 5, 17));
    }

    /** Signs up, passes the identity check, logs in. */
    public CreatedUser active(ApiClient api) {
        CreatedUser user = pending(api);
        assertThat(verification.decide(user.id())).isEqualTo(VerificationJob.Outcome.APPROVED);
        return user;
    }

    /** Signs up with the demo "Reject" last name, fails the identity check, logs in. */
    public CreatedUser rejected(ApiClient api) {
        CreatedUser user = signUpAndLogIn(api, "Reject", LocalDate.of(1990, 5, 17));
        assertThat(verification.decide(user.id())).isEqualTo(VerificationJob.Outcome.REJECTED);
        return user;
    }

    /** What the bank's back office would do (no public endpoint in N1). Guarded like every transition. */
    public void block(UUID userId) {
        int updated = jdbc.update("UPDATE users SET status = 'BLOCKED' WHERE id = ? AND status = 'ACTIVE'", userId);
        assertThat(updated).isEqualTo(1);
    }

    public CreatedUser signUpAndLogIn(ApiClient api, String lastName, LocalDate dateOfBirth) {
        String email = uniqueEmail();
        HttpResponse<String> signUp = api.post("/v1/users")
                .idempotencyKey(UUID.randomUUID().toString())
                .body(signUpBody(email, lastName, dateOfBirth))
                .send();
        assertThat(signUp.statusCode()).isEqualTo(201);
        String publicId = ApiClient.json(signUp).get("id").asString();
        UUID id = PublicId.decode(PublicId.USER, publicId).orElseThrow();
        return new CreatedUser(id, publicId, email, logIn(api, email));
    }

    public static String logIn(ApiClient api, String email) {
        HttpResponse<String> session =
                api.post("/v1/sessions").body("""
                        {"email": "%s", "password": "%s"}
                        """.formatted(email, PASSWORD)).send();
        assertThat(session.statusCode()).isEqualTo(200);
        return ApiClient.json(session).get("accessToken").asString();
    }

    /** The id of the user's only account (their EUR account). */
    public static String mainAccountId(ApiClient api, CreatedUser user) {
        HttpResponse<String> accounts =
                api.get("/v1/accounts").bearer(user.token()).send();
        return ApiClient.json(accounts).get("data").get(0).get("id").asString();
    }

    public static HttpResponse<String> topUp(
            ApiClient api, CreatedUser user, String accountId, long amountMinor, String key) {
        return api.post("/v1/accounts/" + accountId + "/top-ups")
                .bearer(user.token())
                .idempotencyKey(key)
                .body("""
                        {"amount": {"amountMinor": %d, "currency": "EUR"}}
                        """.formatted(amountMinor))
                .send();
    }

    public static long balance(ApiClient api, CreatedUser user, String accountId) {
        HttpResponse<String> account =
                api.get("/v1/accounts/" + accountId).bearer(user.token()).send();
        return ApiClient.json(account).get("balance").get("amountMinor").asLong();
    }
}
