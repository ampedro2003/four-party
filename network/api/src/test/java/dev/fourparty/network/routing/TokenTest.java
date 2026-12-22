package dev.fourparty.network.routing;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.network.ApiClient;
import dev.fourparty.network.IntegrationTest;
import java.net.http.HttpResponse;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;

/**
 * Network tokens (PR8, ADR 0042): provisioning, paying with a token (the issuer sees the real card,
 * marked tokenized), and every way a token can't pay. Responses are checked against acquirer.yaml.
 */
@IntegrationTest
class TokenTest {

    static final String OPERATOR_KEY = "dev-operator-key-change-me";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    ApiClient api;
    FakeIssuer issuer;
    String acquirerKey;
    String otherAcquirerKey;
    String bin;
    String pan;

    @BeforeEach
    void setUp() throws Exception {
        api = new ApiClient(port);
        issuer = new FakeIssuer();
        int n = ThreadLocalRandom.current().nextInt(1_000_000);
        bin = "5" + String.format("%07d", n);
        pan = luhnComplete(bin + "0000123");
        operator("/v1/members/iss-t" + n, """
                {"name": "Issuer", "role": "ISSUER", "endpoint": "%s", "outboundKey": "issuer-outbound-key-0123"}
                """.formatted(issuer.endpoint()));
        operator("/v1/members/iss-t" + n + "/bins/" + bin, null);
        acquirerKey = key("acq-t" + n);
        otherAcquirerKey = key("acq-u" + n);
    }

    @AfterEach
    void tearDown() {
        issuer.close();
    }

    @Test
    void aTokenIsTheNetworksOwnNumberEndingInTheCardsLastFour() {
        HttpResponse<String> first = provision(acquirerKey, "req-1", pan);
        HttpResponse<String> again = provision(acquirerKey, "req-1", pan);

        assertThat(first.statusCode()).isEqualTo(201);
        assertThat(again.statusCode()).isEqualTo(200);
        JsonNode token = ApiClient.json(first);
        assertThat(ApiClient.json(again).get("token").asString())
                .isEqualTo(token.get("token").asString());
        String number = token.get("token").asString();
        assertThat(number).startsWith("499999").hasSize(16).endsWith(pan.substring(pan.length() - 4));
        assertThat(luhn(number)).isTrue();
        // The vault keeps the card encrypted, never in clear.
        assertThat(jdbc.queryForObject(
                        // Searched as bytes: random ciphertext can hold a 0x00, which no text encoding takes.
                        "SELECT count(*) FROM network_tokens WHERE position(convert_to(?, 'UTF8') IN pan_ciphertext) > 0",
                        Long.class,
                        pan))
                .isZero();
    }

    @Test
    void aRequestIdIsForOneCardAndOnlyRoutableLiveCardsAreTokenized() {
        provision(acquirerKey, "req-2", pan);

        assertProblem(provision(acquirerKey, "req-2", luhnComplete(bin + "0000999")), 422, "TOKEN_REQUEST_REUSED");
        assertProblem(provision(acquirerKey, "req-3", "9999990000001239"), 404, "NO_ROUTE");
        assertProblem(provision(acquirerKey, "req-4", pan, 1, 2020), 422, "CARD_EXPIRED");
        String token = ApiClient.json(provision(acquirerKey, "req-5", pan))
                .get("token")
                .asString();
        assertProblem(provision(acquirerKey, "req-6", token), 404, "NO_ROUTE");
    }

    @Test
    void payingWithATokenReachesTheIssuerAsTheRealCardMarkedTokenized() {
        String token = ApiClient.json(provision(acquirerKey, "req-7", pan))
                .get("token")
                .asString();

        assertThat(code(acquirerKey, message(token, "ECOMMERCE"))).isEqualTo("00");

        FakeIssuer.Received forwarded = issuer.authorizations().getFirst();
        assertThat(forwarded.body().get("pan").asString()).isEqualTo(pan);
        assertThat(forwarded.body().get("tokenized").asBoolean()).isTrue();
        assertThat(forwarded.body().has("cvv")).isFalse();
        assertThat(forwarded.raw()).doesNotContain(token);
    }

    @Test
    void aTokenPaysOnlyForItsAcquirerOnlineAndUntilDeleted() {
        JsonNode token = ApiClient.json(provision(acquirerKey, "req-8", pan));
        String number = token.get("token").asString();

        assertThat(code(otherAcquirerKey, message(number, "ECOMMERCE"))).isEqualTo("14");
        assertThat(code(acquirerKey, message(number, "CONTACTLESS"))).isEqualTo("14");
        assertThat(issuer.received).isEmpty();
        assertThat(api.get("/acquirer/v1/network-tokens/" + token.get("id").asString())
                        .against(ApiClient.ACQUIRER)
                        .bearer(otherAcquirerKey)
                        .send()
                        .statusCode())
                .isEqualTo(404);

        HttpResponse<String> deleted = api.delete(
                        "/acquirer/v1/network-tokens/" + token.get("id").asString())
                .against(ApiClient.ACQUIRER)
                .bearer(acquirerKey)
                .send();
        assertThat(ApiClient.json(deleted).get("status").asString()).isEqualTo("DELETED");
        assertThat(code(acquirerKey, message(number, "ECOMMERCE"))).isEqualTo("14");
        assertThat(issuer.received).isEmpty();
    }

    @Test
    void noIssuerCanRegisterABinInTheTokenRange() {
        int n = ThreadLocalRandom.current().nextInt(1_000_000);
        operator("/v1/members/iss-r" + n, """
                {"name": "Issuer", "role": "ISSUER", "endpoint": "%s", "outboundKey": "issuer-outbound-key-0123"}
                """.formatted(issuer.endpoint()));
        for (String prefix : new String[] {"499999", "49999912"}) {
            assertProblem(operator("/v1/members/iss-r" + n + "/bins/" + prefix, null), 409, "BIN_OVERLAPS");
        }
    }

    // --- Helpers

    private HttpResponse<String> provision(String key, String requestId, String number) {
        return provision(key, requestId, number, 12, 2029);
    }

    private HttpResponse<String> provision(String key, String requestId, String number, int month, int year) {
        return api.post("/acquirer/v1/network-tokens")
                .against(ApiClient.ACQUIRER)
                .bearer(key)
                .body("""
                        {"requestId": "%s", "pan": "%s", "expMonth": %d, "expYear": %d}
                        """.formatted(requestId, number, month, year))
                .send();
    }

    private String code(String key, String body) {
        HttpResponse<String> response = api.post("/acquirer/v1/authorizations")
                .against(ApiClient.ACQUIRER)
                .bearer(key)
                .body(body)
                .send();
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return ApiClient.json(response).get("responseCode").asString();
    }

    private static String message(String number, String entryMode) {
        return """
                {"messageId": "m-%s", "stan": "000001", "rrn": "000000000001", "pan": "%s",
                 "expMonth": 12, "expYear": 2029, "amount": {"amountMinor": 1999, "currency": "EUR"},
                 "entryMode": "%s",
                 "merchant": {"name": "Online Shop", "mcc": "5732", "city": "Lisboa", "country": "PT"},
                 "transmittedAt": "2026-12-09T10:00:00Z"}
                """.formatted(UUID.randomUUID(), number, entryMode);
    }

    private String key(String code) {
        return ApiClient.json(operator("/v1/members/" + code, """
                        {"name": "Acquirer", "role": "ACQUIRER"}
                        """))
                .get("issuedKey")
                .asString();
    }

    private HttpResponse<String> operator(String path, String body) {
        ApiClient.Call call = api.put(path).bearer(OPERATOR_KEY);
        return body == null ? call.send() : call.body(body).send();
    }

    private static void assertProblem(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(ApiClient.json(response).get("code").asString()).isEqualTo(code);
    }

    private static String luhnComplete(String partial) {
        for (int d = 0; d < 10; d++) {
            if (luhn(partial + d)) {
                return partial + d;
            }
        }
        throw new IllegalStateException();
    }

    private static boolean luhn(String number) {
        int sum = 0;
        boolean twice = false;
        for (int i = number.length() - 1; i >= 0; i--) {
            int digit = number.charAt(i) - '0';
            if (twice) {
                digit = digit * 2 > 9 ? digit * 2 - 9 : digit * 2;
            }
            sum += digit;
            twice = !twice;
        }
        return sum % 10 == 0;
    }
}
