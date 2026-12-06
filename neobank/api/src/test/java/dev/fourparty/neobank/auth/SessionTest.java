package dev.fourparty.neobank.auth;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.neobank.ApiClient;
import dev.fourparty.neobank.IntegrationTest;
import dev.fourparty.neobank.TestUsers;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import tools.jackson.databind.JsonNode;

/** Logging in and what a token is worth afterwards (ADR 0007). */
@IntegrationTest
class SessionTest {

    @LocalServerPort
    int port;

    @Autowired
    TestUsers users;

    @Autowired
    JwtEncoder encoder;

    @Autowired
    AuthProperties properties;

    ApiClient api;

    @BeforeEach
    void setUp() {
        api = new ApiClient(port);
    }

    @Test
    void returnsATokenThatWorksForTwentyFourHours() {
        TestUsers.CreatedUser user = users.pending(api);
        HttpResponse<String> response = logIn(user.email(), TestUsers.PASSWORD);

        JsonNode session = ApiClient.json(response);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(session.get("tokenType").asString()).isEqualTo("Bearer");
        Instant expiresAt = Instant.parse(session.get("expiresAt").asString());
        assertThat(Duration.between(Instant.now(), expiresAt)).isBetween(Duration.ofHours(23), Duration.ofHours(24));

        HttpResponse<String> me = api.get("/v1/users/me")
                .bearer(session.get("accessToken").asString())
                .send();
        assertThat(me.statusCode()).isEqualTo(200);
    }

    @Test
    void wrongPasswordAndUnknownEmailLookTheSame() {
        TestUsers.CreatedUser user = users.pending(api);

        HttpResponse<String> wrongPassword = logIn(user.email(), "not the password");
        HttpResponse<String> unknownEmail = logIn(TestUsers.uniqueEmail(), TestUsers.PASSWORD);

        assertThat(wrongPassword.statusCode()).isEqualTo(401);
        assertThat(unknownEmail.statusCode()).isEqualTo(401);
        JsonNode a = ApiClient.json(wrongPassword);
        JsonNode b = ApiClient.json(unknownEmail);
        assertThat(a.get("code").asString()).isEqualTo("INVALID_CREDENTIALS");
        assertThat(a.get("code")).isEqualTo(b.get("code"));
        assertThat(a.get("detail")).isEqualTo(b.get("detail"));
    }

    @Test
    void acceptsTheEmailInAnyCase() {
        TestUsers.CreatedUser user = users.pending(api);

        assertThat(logIn(user.email().toUpperCase(java.util.Locale.ROOT), TestUsers.PASSWORD)
                        .statusCode())
                .isEqualTo(200);
    }

    @Test
    void letsRejectedUsersLogInToSeeTheirStatus() {
        TestUsers.CreatedUser user = users.rejected(api);

        HttpResponse<String> me = api.get("/v1/users/me").bearer(user.token()).send();

        assertThat(ApiClient.json(me).get("status").asString()).isEqualTo("REJECTED");
    }

    @Test
    void blockingAUserInvalidatesTheirTokenImmediately() {
        TestUsers.CreatedUser user = users.active(api);
        users.block(user.id());

        HttpResponse<String> withOldToken =
                api.get("/v1/users/me").bearer(user.token()).send();
        HttpResponse<String> newLogin = logIn(user.email(), TestUsers.PASSWORD);

        assertThat(withOldToken.statusCode()).isEqualTo(401);
        assertThat(ApiClient.json(withOldToken).get("code").asString()).isEqualTo("USER_BLOCKED");
        assertThat(newLogin.statusCode()).isEqualTo(401);
        assertThat(ApiClient.json(newLogin).get("code").asString()).isEqualTo("USER_BLOCKED");
    }

    @Test
    void refusesRequestsWithoutAToken() {
        HttpResponse<String> response = api.get("/v1/users/me").send();

        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(ApiClient.json(response).get("code").asString()).isEqualTo("UNAUTHORIZED");
        assertThat(response.headers().firstValue("WWW-Authenticate")).hasValue("Bearer");
    }

    @Test
    void refusesATamperedToken() {
        TestUsers.CreatedUser user = users.pending(api);
        String token = user.token();
        // Change one character in the middle of the signature (the part after the last dot). Not the last
        // character: in base64url its low bits are padding, so some changes there decode to the same bytes.
        int at = token.lastIndexOf('.') + 10;
        char c = token.charAt(at);
        String tampered = token.substring(0, at) + (c == 'A' ? 'B' : 'A') + token.substring(at + 1);

        HttpResponse<String> response = api.get("/v1/users/me").bearer(tampered).send();

        assertThat(response.statusCode()).isEqualTo(401);
    }

    @Test
    void refusesAnExpiredToken() {
        TestUsers.CreatedUser user = users.pending(api);
        // Issued 25 hours ago with the real key: the signature is valid, only exp has passed.
        Clock yesterday = Clock.fixed(Instant.now().minus(Duration.ofHours(25)), ZoneOffset.UTC);
        String expired = new TokenService(encoder, properties, yesterday)
                .issue(user.id())
                .value();

        HttpResponse<String> response = api.get("/v1/users/me").bearer(expired).send();

        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(ApiClient.json(response).get("code").asString()).isEqualTo("UNAUTHORIZED");
    }

    @Test
    void refusesAValidlySignedTokenForAUserThatDoesNotExist() {
        String token = new TokenService(encoder, properties, Clock.systemUTC())
                .issue(java.util.UUID.randomUUID())
                .value();

        HttpResponse<String> response = api.get("/v1/users/me").bearer(token).send();

        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(ApiClient.json(response).get("code").asString()).isEqualTo("UNAUTHORIZED");
    }

    @Test
    void ignoresAStaleBearerTokenWhenLoggingIn() {
        TestUsers.CreatedUser user = users.pending(api);

        HttpResponse<String> response = api.post("/v1/sessions")
                .bearer("expired.or-garbled.token")
                .body("""
                        {"email": "%s", "password": "%s"}
                        """.formatted(user.email(), TestUsers.PASSWORD))
                .send();

        assertThat(response.statusCode()).isEqualTo(200);
    }

    @Test
    void refusesALoginWithoutAPassword() {
        HttpResponse<String> response =
                api.post("/v1/sessions").body("{\"email\": \"a@b.pt\"}").send();

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(ApiClient.json(response).get("code").asString()).isEqualTo("VALIDATION_FAILED");
    }

    private HttpResponse<String> logIn(String email, String password) {
        return api.post("/v1/sessions").body("""
                        {"email": "%s", "password": "%s"}
                        """.formatted(email, password)).send();
    }
}
