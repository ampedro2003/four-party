package dev.fourparty.network.routing;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.network.ApiClient;
import dev.fourparty.network.IntegrationTest;
import dev.fourparty.network.clearing.ClearingOutboxWorker;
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
 * Stand-in processing (ADR 0045) end to end: the operator sets an issuer's limits, the issuer stops
 * answering, and the network approves within them, then advises the issuer until it applies the advice.
 * Responses are checked against operator.yaml and acquirer.yaml, advices against issuer.yaml.
 */
@IntegrationTest
class StandInTest {

    static final String OPERATOR_KEY = "dev-operator-key-change-me";

    @LocalServerPort
    int port;

    @Autowired
    AdviceOutboxWorker advices;

    @Autowired
    ReversalOutboxWorker reversals;

    @Autowired
    ClearingOutboxWorker clearing;

    @Autowired
    JdbcTemplate jdbc;

    ApiClient api;
    FakeIssuer issuer;
    String issuerCode;
    String acquirerCode;
    String acquirerKey;
    String bin;

    @BeforeEach
    void setUp() throws Exception {
        api = new ApiClient(port);
        issuer = new FakeIssuer();
        int n = ThreadLocalRandom.current().nextInt(1_000_000);
        issuerCode = "iss-s" + n;
        acquirerCode = "acq-s" + n;
        bin = "4" + String.format("%07d", n);
        operator("/v1/members/" + issuerCode, """
                {"name": "Issuer", "role": "ISSUER", "endpoint": "%s", "outboundKey": "issuer-outbound-key-0123"}
                """.formatted(issuer.endpoint()));
        operator("/v1/members/" + issuerCode + "/bins/" + bin, null);
        acquirerKey = ApiClient.json(operator("/v1/members/" + acquirerCode, """
                        {"name": "Acquirer", "role": "ACQUIRER"}
                        """))
                .get("issuedKey")
                .asString();
    }

    @AfterEach
    void tearDown() {
        issuer.close();
        // Leave nothing due behind for another test's runOnce() (they share the database).
        jdbc.update("UPDATE issuer_advice_outbox SET status = 'DELIVERED', delivered_at = now(), pan_ciphertext = NULL"
                + " WHERE status = 'PENDING'");
        jdbc.update(
                "UPDATE issuer_reversal_outbox SET status = 'DELIVERED', delivered_at = now() WHERE status = 'PENDING'");
        jdbc.update(
                "UPDATE issuer_clearing_batches SET status = 'DELIVERED', delivered_at = now() WHERE status = 'PENDING'");
    }

    @Test
    void approvesAKnownCardWithinTheLimitsAndAdvisesTheIssuerUntilItApplies() {
        standIn(5_000, 8_000, false);
        String card = bin + "00001234";
        assertThat(authorize(card, 1_000, "CONTACTLESS")
                        .get("authorizationCode")
                        .asString())
                .isEqualTo("A1B2C3");

        issuer.mode = FakeIssuer.Mode.ERROR;
        String id = "m-" + UUID.randomUUID();
        JsonNode answer = authorize(id, card, 3_000, "CONTACTLESS");

        assertThat(answer.get("responseCode").asString()).isEqualTo("00");
        String code = answer.get("authorizationCode").asString();
        assertThat(code).matches("^[0-9A-Z]{6}$").isNotEqualTo("A1B2C3");
        assertThat(jdbc.queryForObject(
                        "SELECT stand_in FROM authorizations WHERE acquirer_message_id = ?", Boolean.class, id))
                .isTrue();
        // No reversal: the issuer gets an advice instead, and the card number waits for it encrypted.
        assertThat(count(
                        "SELECT count(*) FROM issuer_reversal_outbox o JOIN authorizations a ON a.id = o.authorization_id"
                                + " WHERE a.acquirer_message_id = ?",
                        id))
                .isZero();
        assertThat(count(
                        "SELECT count(*) FROM issuer_advice_outbox o JOIN authorizations a ON a.id = o.authorization_id"
                                + " WHERE a.acquirer_message_id = ? AND o.pan_ciphertext IS NOT NULL",
                        id))
                .isOne();
        // A resend gets the stored answer, the issuer still down.
        assertThat(authorize(id, card, 3_000, "CONTACTLESS")
                        .get("authorizationCode")
                        .asString())
                .isEqualTo(code);

        // The issuer is still down: the advice waits and retries.
        assertThat(advices.runOnce()).isZero();
        jdbc.update(
                "UPDATE issuer_advice_outbox SET next_attempt_at = now() - interval '1 second' WHERE status = 'PENDING'");
        issuer.mode = FakeIssuer.Mode.APPROVE;
        assertThat(advices.runOnce()).isEqualTo(1);

        FakeIssuer.Received advice = issuer.advices().getLast();
        ApiClient.ISSUER.assertRequestMatches(advice.path(), advice.raw());
        String forwarded =
                issuer.authorizations().getLast().body().get("messageId").asString();
        assertThat(advice.body().get("originalMessageId").asString()).isEqualTo(forwarded);
        assertThat(advice.body().get("messageId").asString()).startsWith("nwa-");
        assertThat(advice.body().get("pan").asString()).isEqualTo(card);
        assertThat(advice.body().get("authorizationCode").asString()).isEqualTo(code);
        assertThat(advice.body().get("amount").get("amountMinor").asLong()).isEqualTo(3_000);
        assertThat(advice.body().get("reason").asString()).isEqualTo("ISSUER_UNAVAILABLE");
        assertThat(advice.body().has("cvv")).isFalse();
        // Delivered once; the card number is gone.
        assertThat(advices.runOnce()).isZero();
        assertThat(count(
                        "SELECT count(*) FROM issuer_advice_outbox WHERE pan_ciphertext IS NOT NULL"
                                + " AND authorization_id = (SELECT id FROM authorizations WHERE acquirer_message_id = ?)",
                        id))
                .isZero();
    }

    @Test
    void declinesAndReversesOutsideTheLimits() {
        standIn(5_000, 6_000, false);
        String card = bin + "00005678";
        authorize(card, 1_000, "CONTACTLESS");
        issuer.mode = FakeIssuer.Mode.ERROR;

        assertThat(code(card, 5_001, "CONTACTLESS"))
                .as("over the per-payment limit")
                .isEqualTo("91");
        assertThat(code(card, 1_000, "ECOMMERCE")).as("card not present").isEqualTo("91");
        assertThat(code(bin + "00009999", 1_000, "CONTACTLESS"))
                .as("a card never approved")
                .isEqualTo("91");
        assertThat(code(card, 4_000, "CONTACTLESS")).isEqualTo("00");
        assertThat(code(card, 2_001, "CONTACTLESS")).as("over the daily limit").isEqualTo("91");
        assertThat(code(card, 2_000, "CONTACTLESS"))
                .as("exactly the rest of it")
                .isEqualTo("00");
        assertThat(code(card, 1, "CONTACTLESS")).isEqualTo("91");

        // Each decline is reversed, as without stand-in (ADR 0023).
        assertThat(count(
                        "SELECT count(*) FROM issuer_reversal_outbox o JOIN authorizations a ON a.id = o.authorization_id"
                                + " WHERE a.issuer_id = (SELECT id FROM members WHERE code = ?)",
                        issuerCode))
                .isEqualTo(5);
    }

    @Test
    void allowsCardNotPresentOnlyWhenTheIssuerSaysSo() {
        standIn(5_000, 8_000, true);
        String card = bin + "00004321";
        authorize(card, 1_000, "CONTACTLESS");
        issuer.mode = FakeIssuer.Mode.ERROR;
        assertThat(code(card, 1_000, "ECOMMERCE")).isEqualTo("00");
    }

    @Test
    void neverStandsInWithoutLimitsOrAfterTheyAreRemoved() {
        String card = bin + "00002222";
        authorize(card, 1_000, "CONTACTLESS");
        issuer.mode = FakeIssuer.Mode.ERROR;
        assertThat(code(card, 1_000, "CONTACTLESS")).isEqualTo("91");

        standIn(5_000, 8_000, false);
        HttpResponse<String> removed = api.delete("/v1/members/" + issuerCode + "/stand-in")
                .bearer(OPERATOR_KEY)
                .send();
        assertThat(removed.statusCode()).isEqualTo(204);
        assertThat(code(card, 1_000, "CONTACTLESS")).isEqualTo("91");
        assertThat(api.get("/v1/members/" + issuerCode + "/stand-in")
                        .bearer(OPERATOR_KEY)
                        .send()
                        .statusCode())
                .isEqualTo(404);
    }

    @Test
    void clearingWaitsUntilTheIssuerHasTheAdvice() {
        standIn(5_000, 8_000, false);
        String card = bin + "00003333";
        authorize(card, 1_000, "CONTACTLESS");
        issuer.mode = FakeIssuer.Mode.ERROR;
        String id = "m-" + UUID.randomUUID();
        authorize(id, card, 2_000, "CONTACTLESS");
        issuer.mode = FakeIssuer.Mode.APPROVE;

        HttpResponse<String> presented = api.post("/acquirer/v1/clearing-batches")
                .against(ApiClient.ACQUIRER)
                .bearer(acquirerKey)
                .body("""
                        {"batchId": "b-%s", "records": [
                          {"recordId": "r-%s", "originalMessageId": "%s", "amount": {"amountMinor": 2000, "currency": "EUR"}}]}
                        """.formatted(UUID.randomUUID(), UUID.randomUUID(), id))
                .send();
        assertThat(presented.statusCode()).isEqualTo(200);
        assertThat(ApiClient.json(presented).get("records").get(0).get("status").asString())
                .isEqualTo("ACCEPTED");

        // The advice isn't delivered yet: the batch waits for it.
        assertThat(clearing.runOnce()).isZero();
        assertThat(issuer.clearingBatches()).isEmpty();
        assertThat(advices.runOnce()).isEqualTo(1);
        assertThat(clearing.runOnce()).isEqualTo(1);
        assertThat(issuer.clearingBatches()).hasSize(1);
    }

    @Test
    void theOperatorSetsReadsAndRemovesAnIssuersLimits() {
        HttpResponse<String> put = api.put("/v1/members/" + issuerCode + "/stand-in")
                .bearer(OPERATOR_KEY)
                .body("""
                        {"currency": "EUR", "maxAmountMinor": 5000, "dailyAmountMinor": 15000, "cardNotPresent": false}
                        """)
                .send();
        assertThat(put.statusCode()).isEqualTo(200);
        JsonNode set = ApiClient.json(put);
        assertThat(set.get("issuer").asString()).isEqualTo(issuerCode);
        assertThat(set.get("dailyAmountMinor").asLong()).isEqualTo(15_000);

        HttpResponse<String> got = api.get("/v1/members/" + issuerCode + "/stand-in")
                .bearer(OPERATOR_KEY)
                .send();
        assertThat(got.statusCode()).isEqualTo(200);
        assertThat(ApiClient.json(got).get("maxAmountMinor").asLong()).isEqualTo(5_000);

        HttpResponse<String> perPaymentOverDaily = api.put("/v1/members/" + issuerCode + "/stand-in")
                .bearer(OPERATOR_KEY)
                .body("""
                        {"currency": "EUR", "maxAmountMinor": 5000, "dailyAmountMinor": 4000, "cardNotPresent": false}
                        """)
                .send();
        assertThat(perPaymentOverDaily.statusCode()).isEqualTo(400);

        HttpResponse<String> forAnAcquirer = api.put("/v1/members/" + acquirerCode + "/stand-in")
                .bearer(OPERATOR_KEY)
                .body("""
                        {"currency": "EUR", "maxAmountMinor": 5000, "dailyAmountMinor": 15000, "cardNotPresent": false}
                        """)
                .send();
        assertThat(forAnAcquirer.statusCode()).isEqualTo(409);
        assertThat(ApiClient.json(forAnAcquirer).get("code").asString()).isEqualTo("NOT_AN_ISSUER");

        HttpResponse<String> nobody = api.get("/v1/members/no-such-member/stand-in")
                .bearer(OPERATOR_KEY)
                .send();
        assertThat(nobody.statusCode()).isEqualTo(404);
    }

    // --- Helpers.

    private void standIn(long max, long daily, boolean cardNotPresent) {
        HttpResponse<String> response = api.put("/v1/members/" + issuerCode + "/stand-in")
                .bearer(OPERATOR_KEY)
                .body("""
                        {"currency": "EUR", "maxAmountMinor": %d, "dailyAmountMinor": %d, "cardNotPresent": %s}
                        """.formatted(max, daily, cardNotPresent))
                .send();
        assertThat(response.statusCode()).isEqualTo(200);
    }

    private HttpResponse<String> operator(String path, String body) {
        ApiClient.Call call = api.put(path).bearer(OPERATOR_KEY);
        return body == null ? call.send() : call.body(body).send();
    }

    private JsonNode authorize(String pan, long amountMinor, String entryMode) {
        return authorize("m-" + UUID.randomUUID(), pan, amountMinor, entryMode);
    }

    private JsonNode authorize(String id, String pan, long amountMinor, String entryMode) {
        HttpResponse<String> response = api.post("/acquirer/v1/authorizations")
                .against(ApiClient.ACQUIRER)
                .bearer(acquirerKey)
                .body("""
                        {"messageId": "%s", "stan": "000001", "rrn": "000000000001", "pan": "%s",
                         "expMonth": 12, "expYear": 2029, "amount": {"amountMinor": %d, "currency": "EUR"},
                         "entryMode": "%s", %s
                         "merchant": {"name": "Coffee Corner", "mcc": "5814", "city": "Lisboa", "country": "PT"},
                         "transmittedAt": "2026-12-24T10:00:00Z"}
                        """.formatted(
                        id, pan, amountMinor, entryMode, entryMode.equals("ECOMMERCE") ? "\"cvv\": \"123\"," : ""))
                .send();
        assertThat(response.statusCode()).isEqualTo(200);
        return ApiClient.json(response);
    }

    private String code(String pan, long amountMinor, String entryMode) {
        return authorize(pan, amountMinor, entryMode).get("responseCode").asString();
    }

    private long count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }
}
