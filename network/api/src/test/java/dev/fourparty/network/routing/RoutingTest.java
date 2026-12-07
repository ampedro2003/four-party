package dev.fourparty.network.routing;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.network.ApiClient;
import dev.fourparty.network.IntegrationTest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;

/**
 * Authorization routing (C2 design; ADR 0023) end to end: a real acquirer key, the registry, and a real
 * HTTP issuer ({@link FakeIssuer}) whose behaviour each test chooses. Responses are checked against
 * contracts/network/v1/acquirer.yaml.
 */
@IntegrationTest
class RoutingTest {

    static final String OPERATOR_KEY = "dev-operator-key-change-me";
    static final String ISSUER_KEY = "issuer-outbound-key-0123";

    @LocalServerPort
    int port;

    @Autowired
    ReversalOutboxWorker outbox;

    @Autowired
    JdbcTemplate jdbc;

    ApiClient api;
    FakeIssuer issuer;
    String issuerCode;
    String acquirerKey;
    String bin;

    @BeforeEach
    void setUp() throws Exception {
        api = new ApiClient(port);
        issuer = new FakeIssuer();
        int n = ThreadLocalRandom.current().nextInt(1_000_000);
        issuerCode = "iss-" + n;
        bin = "5" + String.format("%07d", n);
        operator("/v1/members/" + issuerCode, """
                {"name": "Issuer", "role": "ISSUER", "endpoint": "%s", "outboundKey": "%s"}
                """.formatted(issuer.endpoint(), ISSUER_KEY));
        operator("/v1/members/" + issuerCode + "/bins/" + bin, null);
        acquirerKey = ApiClient.json(operator("/v1/members/acq-" + n, """
                        {"name": "Acquirer", "role": "ACQUIRER"}
                        """))
                .get("issuedKey")
                .asString();
    }

    @AfterEach
    void tearDown() {
        issuer.close();
    }

    @Test
    void routesByBinToTheIssuerAndReturnsItsAnswer() {
        String id = "m-" + UUID.randomUUID();
        JsonNode answer = authorize(message(id, bin + "00001234"));

        assertThat(answer.get("responseCode").asString()).isEqualTo("00");
        assertThat(answer.get("authorizationCode").asString()).isEqualTo("A1B2C3");
        FakeIssuer.Received forwarded = issuer.authorizations().getFirst();
        assertThat(forwarded.authorization()).isEqualTo("Bearer " + ISSUER_KEY);
        assertThat(forwarded.body().get("messageId").asString()).startsWith("nw-");
        assertThat(forwarded.body().get("acquirerId").asString()).startsWith("acq-");
        assertThat(forwarded.body().get("pan").asString()).isEqualTo(bin + "00001234");
        // The network keeps no card number: only its first six and last four digits.
        assertThat(jdbc.queryForObject(
                        "SELECT bin_prefix || '..' || last4 FROM authorizations WHERE acquirer_message_id = ?",
                        String.class,
                        id))
                .isEqualTo(bin.substring(0, 6) + "..1234");
    }

    @Test
    void passesDeclinesThrough() {
        issuer.mode = FakeIssuer.Mode.DECLINE_51;
        assertThat(code(message("m-" + UUID.randomUUID(), bin + "00001234"))).isEqualTo("51");
    }

    @Test
    void noIssuerOwnsTheNumber() {
        assertThat(code(message("m-" + UUID.randomUUID(), "9999990000001234"))).isEqualTo("14");
        assertThat(issuer.received).isEmpty();
    }

    @Test
    void aSuspendedIssuerIsNotCalled() {
        api.patch("/v1/members/" + issuerCode)
                .bearer(OPERATOR_KEY)
                .body("{\"status\": \"SUSPENDED\"}")
                .send();
        assertThat(code(message("m-" + UUID.randomUUID(), bin + "00001234"))).isEqualTo("91");
        assertThat(issuer.received).isEmpty();
    }

    @Test
    void aSlowIssuerGets91AndAReversalUntilItIsDelivered() {
        issuer.mode = FakeIssuer.Mode.SLOW;
        String id = "m-" + UUID.randomUUID();
        assertThat(code(message(id, bin + "00001234"))).isEqualTo("91");

        // The issuer is down for a while: the reversal waits and retries.
        issuer.mode = FakeIssuer.Mode.ERROR;
        assertThat(outbox.runOnce()).isZero();
        jdbc.update("UPDATE issuer_reversal_outbox SET next_attempt_at = now() - interval '1 second'");
        issuer.mode = FakeIssuer.Mode.APPROVE;
        assertThat(outbox.runOnce()).isEqualTo(1);

        FakeIssuer.Received reversal = issuer.reversals().getLast();
        String forwardedId =
                issuer.authorizations().getFirst().body().get("messageId").asString();
        assertThat(reversal.body().get("originalMessageId").asString()).isEqualTo(forwardedId);
        assertThat(reversal.body().get("reason").asString()).isEqualTo("TIMEOUT");
        // Delivered once; nothing left to send.
        assertThat(outbox.runOnce()).isZero();
        // The late answer doesn't change what the acquirer was told.
        assertThat(code(message(id, bin + "00001234"))).isEqualTo("91");
    }

    @Test
    void aMalformedIssuerAnswerIs91AndReversed() {
        issuer.mode = FakeIssuer.Mode.MALFORMED;
        assertThat(code(message("m-" + UUID.randomUUID(), bin + "00001234"))).isEqualTo("91");
        issuer.mode = FakeIssuer.Mode.APPROVE;
        assertThat(outbox.runOnce()).isEqualTo(1);
        assertThat(issuer.reversals()).hasSize(1);
    }

    @Test
    void anIssuer94IsNoAnswerAndIsReversed() {
        issuer.mode = FakeIssuer.Mode.DUPLICATE_94;
        assertThat(code(message("m-" + UUID.randomUUID(), bin + "00001234"))).isEqualTo("91");
        assertThat(outbox.runOnce()).isEqualTo(1);
    }

    @Test
    void anAuthorizationNeverConcludedIsTimedOutAndReversed() {
        String id = "m-" + UUID.randomUUID();
        authorize(message(id, bin + "00001234"));
        // As if the network had died between its two transactions: put the row back to PENDING, old.
        jdbc.update("""
                UPDATE authorizations SET status = 'PENDING', response_code = NULL, authorization_code = NULL,
                    answered_at = NULL, created_at = now() - interval '10 minutes'
                WHERE acquirer_message_id = ?
                """, id);

        assertThat(outbox.runOnce()).isEqualTo(1);
        assertThat(issuer.reversals()).hasSize(1);
        assertThat(code(message(id, bin + "00001234"))).isEqualTo("91");
    }

    @Test
    void addingASecurityCodeMakesADifferentMessage() {
        String id = "m-" + UUID.randomUUID();
        authorize(message(id, bin + "00001234"));
        String withCvv = message(id, bin + "00001234").replace("\"pan\"", "\"cvv\": \"123\", \"pan\"");
        assertThat(code(withCvv)).isEqualTo("94");
        assertThat(issuer.authorizations()).hasSize(1);
    }

    @Test
    void invalidRequestsAre400AsTheContractSays() {
        HttpResponse<String> zero = api.post("/acquirer/v1/authorizations")
                .against(ApiClient.ACQUIRER)
                .bearer(acquirerKey)
                .body(message("m-" + UUID.randomUUID(), bin + "00001234").replace("350", "0"))
                .send();
        HttpResponse<String> notJson = api.post("/acquirer/v1/authorizations")
                .against(ApiClient.ACQUIRER)
                .bearer(acquirerKey)
                .body("{")
                .send();
        assertThat(zero.statusCode()).isEqualTo(400);
        assertThat(ApiClient.json(zero).get("code").asString()).isEqualTo("VALIDATION_FAILED");
        assertThat(notJson.statusCode()).isEqualTo(400);
        assertThat(issuer.received).isEmpty();
    }

    @Test
    void aResendGetsTheStoredAnswerAndDifferentContentIs94() {
        String id = "m-" + UUID.randomUUID();
        authorize(message(id, bin + "00001234"));
        authorize(message(id, bin + "00001234"));

        assertThat(issuer.authorizations()).hasSize(1);
        assertThat(code(message(id, bin + "00005678"))).isEqualTo("94");
    }

    @Test
    void concurrentDuplicatesReachTheIssuerAsOneMessage() throws Exception {
        issuer.mode = FakeIssuer.Mode.SLOW;
        issuer.slowMillis = 200;
        String id = "m-" + UUID.randomUUID();
        List<CompletableFuture<String>> futures = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            futures.add(CompletableFuture.supplyAsync(() -> code(message(id, bin + "00001234"))));
        }
        for (CompletableFuture<String> future : futures) {
            assertThat(future.get()).isEqualTo("00");
        }
        assertThat(issuer.authorizations().stream()
                        .map(r -> r.body().get("messageId").asString())
                        .distinct())
                .hasSize(1);
    }

    @Test
    void anAcquirerReversalIsDeliveredToTheIssuer() {
        String id = "m-" + UUID.randomUUID();
        authorize(message(id, bin + "00001234"));

        assertThat(reverse(id).get("responseCode").asString()).isEqualTo("00");
        assertThat(reverse(id).get("responseCode").asString()).isEqualTo("00");
        assertThat(outbox.runOnce()).isEqualTo(1);
        assertThat(issuer.reversals()).hasSize(1);
        assertThat(issuer.reversals().getFirst().body().get("reason").asString())
                .isEqualTo("CANCELLED");
    }

    @Test
    void aReversalBeforeItsAuthorizationDeclinesItWithoutForwarding() {
        String id = "m-" + UUID.randomUUID();
        reverse(id);
        assertThat(code(message(id, bin + "00001234"))).isEqualTo("05");
        assertThat(issuer.received).isEmpty();
    }

    @Test
    void onlyActiveAcquirersMayCall() {
        HttpResponse<String> none = api.post("/acquirer/v1/authorizations")
                .against(ApiClient.ACQUIRER)
                .body(message("m-x", bin + "00001234"))
                .send();
        HttpResponse<String> operatorKey = api.post("/acquirer/v1/authorizations")
                .against(ApiClient.ACQUIRER)
                .bearer(OPERATOR_KEY)
                .body(message("m-x", bin + "00001234"))
                .send();
        assertThat(none.statusCode()).isEqualTo(401);
        assertThat(operatorKey.statusCode()).isEqualTo(401);
        // And an acquirer key doesn't open the operator API.
        assertThat(api.get("/v1/members").bearer(acquirerKey).send().statusCode())
                .isEqualTo(401);
    }

    // --- Helpers.

    private HttpResponse<String> operator(String path, String body) {
        ApiClient.Call call = api.put(path).bearer(OPERATOR_KEY);
        return body == null ? call.send() : call.body(body).send();
    }

    private static String message(String id, String pan) {
        return """
                {"messageId": "%s", "stan": "000001", "rrn": "000000000001", "pan": "%s",
                 "expMonth": 12, "expYear": 2029, "amount": {"amountMinor": 350, "currency": "EUR"},
                 "entryMode": "CONTACTLESS",
                 "merchant": {"name": "Coffee Corner", "mcc": "5814", "city": "Lisboa", "country": "PT"},
                 "transmittedAt": "2026-12-06T10:00:00Z"}
                """.formatted(id, pan);
    }

    private JsonNode authorize(String body) {
        HttpResponse<String> response = api.post("/acquirer/v1/authorizations")
                .against(ApiClient.ACQUIRER)
                .bearer(acquirerKey)
                .body(body)
                .send();
        assertThat(response.statusCode()).isEqualTo(200);
        return ApiClient.json(response);
    }

    private String code(String body) {
        return authorize(body).get("responseCode").asString();
    }

    private JsonNode reverse(String originalId) {
        HttpResponse<String> response = api.post("/acquirer/v1/reversals")
                .against(ApiClient.ACQUIRER)
                .bearer(acquirerKey)
                .body("""
                        {"messageId": "r-%s", "originalMessageId": "%s", "reason": "CANCELLED",
                         "transmittedAt": "2026-12-06T10:00:05Z"}
                        """.formatted(UUID.randomUUID(), originalId))
                .send();
        assertThat(response.statusCode()).isEqualTo(200);
        return ApiClient.json(response);
    }
}
