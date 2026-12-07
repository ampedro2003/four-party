package dev.fourparty.processor.payment;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.processor.ApiClient;
import dev.fourparty.processor.IntegrationTest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

/**
 * Payments end to end against a real HTTP network ({@link FakeNetwork}), checked against
 * contracts/processor/v1/payments.yaml (PR2 design; ADR 0025).
 */
@IntegrationTest
class PaymentTest {

    static final String OPERATOR_KEY = "dev-operator-key-change-me";
    /** Luhn-valid. */
    static final String CARD = "4895370000000015";

    static final FakeNetwork NETWORK = new FakeNetwork();

    @DynamicPropertySource
    static void network(DynamicPropertyRegistry registry) {
        registry.add("processor.network.url", NETWORK::url);
        registry.add("processor.network.key", () -> "test-acquirer-key");
    }

    @AfterAll
    static void stopNetwork() {
        NETWORK.close();
    }

    @LocalServerPort
    int port;

    @Autowired
    ReversalOutboxWorker outbox;

    @Autowired
    JdbcTemplate jdbc;

    ApiClient api;
    String key;
    String code;

    @AfterEach
    void everyRequestMatchedTheNetworksSpec() {
        assertThat(NETWORK.specViolations).isEmpty();
    }

    @BeforeEach
    void setUp() {
        NETWORK.reset();
        api = new ApiClient(port);
        code = "shop-" + ThreadLocalRandom.current().nextInt(1_000_000_000);
        api.put("/admin/v1/merchants/" + code).bearer(OPERATOR_KEY).body("""
                        {"name": "Coffee Corner", "mcc": "5814", "city": "Lisboa", "country": "PT"}
                        """).send();
        key = ApiClient.json(api.put("/admin/v1/merchants/" + code + "/api-keys/till")
                        .bearer(OPERATOR_KEY)
                        .send())
                .get("key")
                .asString();
    }

    @Test
    void authorizesThroughTheNetwork() {
        JsonNode payment = ApiClient.json(pay(UUID.randomUUID().toString(), body(350)));

        assertThat(payment.get("status").asString()).isEqualTo("AUTHORIZED");
        assertThat(payment.get("authorizationCode").asString()).isEqualTo("A1B2C3");
        assertThat(payment.get("card").get("last4").asString()).isEqualTo("0015");
        assertThat(payment.get("card").get("bin").asString()).isEqualTo("489537");

        FakeNetwork.Received sent = NETWORK.authorizations().getFirst();
        assertThat(sent.authorization()).isEqualTo("Bearer test-acquirer-key");
        assertThat(sent.body().get("messageId").asString()).startsWith("pay-");
        assertThat(sent.body().get("pan").asString()).isEqualTo(CARD);
        assertThat(sent.body().get("merchant").get("name").asString()).isEqualTo("Coffee Corner");
        assertThat(sent.body().get("merchant").get("mcc").asString()).isEqualTo("5814");
        assertThat(sent.body().get("amount").get("amountMinor").asLong()).isEqualTo(350);

        // No card number at rest, and every transition recorded.
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM payments WHERE card_bin || card_last4 = ? OR request_fingerprint LIKE ?",
                        Long.class,
                        CARD,
                        "%" + CARD + "%"))
                .isZero();
        assertThat(events(payment)).containsExactly("RECEIVED", "AUTHORIZED");
    }

    @Test
    void declinesWithTheReasonInTheMerchantsWords() {
        NETWORK.mode = FakeNetwork.Mode.DECLINE_51;
        JsonNode payment = ApiClient.json(pay(UUID.randomUUID().toString(), body(350)));

        assertThat(payment.get("status").asString()).isEqualTo("DECLINED");
        assertThat(payment.get("responseCode").asString()).isEqualTo("51");
        assertThat(payment.get("declineReason").asString()).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(payment.has("authorizationCode")).isFalse();
    }

    @Test
    void aNetwork91IsADeclineTheNetworkReverses() {
        NETWORK.mode = FakeNetwork.Mode.ISSUER_DOWN_91;
        JsonNode payment = ApiClient.json(pay(UUID.randomUUID().toString(), body(350)));

        assertThat(payment.get("declineReason").asString()).isEqualTo("ISSUER_UNAVAILABLE");
        assertThat(outbox.runOnce()).isZero();
        assertThat(NETWORK.reversals()).isEmpty();
    }

    @Test
    void noAnswerFailsThePaymentAndReversesItUntilAccepted() {
        NETWORK.mode = FakeNetwork.Mode.SLOW;
        JsonNode payment = ApiClient.json(pay(UUID.randomUUID().toString(), body(350)));
        assertThat(payment.get("status").asString()).isEqualTo("FAILED");
        assertThat(payment.get("declineReason").asString()).isEqualTo("NETWORK_UNAVAILABLE");

        NETWORK.mode = FakeNetwork.Mode.ERROR;
        assertThat(outbox.runOnce()).isZero();
        jdbc.update("UPDATE network_reversal_outbox SET next_attempt_at = now() - interval '1 second'");
        NETWORK.mode = FakeNetwork.Mode.APPROVE;
        assertThat(outbox.runOnce()).isEqualTo(1);
        assertThat(outbox.runOnce()).isZero();

        FakeNetwork.Received reversal = NETWORK.reversals().getLast();
        assertThat(reversal.body().get("originalMessageId").asString())
                .isEqualTo(NETWORK.authorizations()
                        .getFirst()
                        .body()
                        .get("messageId")
                        .asString());
        assertThat(reversal.body().get("reason").asString()).isEqualTo("TIMEOUT");
    }

    @Test
    void aNetworkRefusalFailsWithoutAReversal() {
        NETWORK.mode = FakeNetwork.Mode.REJECT_401;
        JsonNode payment = ApiClient.json(pay(UUID.randomUUID().toString(), body(350)));
        assertThat(payment.get("status").asString()).isEqualTo("FAILED");
        assertThat(payment.get("declineReason").asString()).isEqualTo("NETWORK_REJECTED");
        assertThat(outbox.runOnce()).isZero();
        assertThat(NETWORK.reversals()).isEmpty();
    }

    @Test
    void aRequestStillRunningIs409WithRetryAfter() throws Exception {
        NETWORK.mode = FakeNetwork.Mode.SLOW;
        NETWORK.slowMillis = 400;
        String idempotencyKey = UUID.randomUUID().toString();
        CompletableFuture<HttpResponse<String>> first =
                CompletableFuture.supplyAsync(() -> pay(idempotencyKey, body(350)));
        while (NETWORK.authorizations().isEmpty()) {
            Thread.onSpinWait();
        }
        HttpResponse<String> second = pay(idempotencyKey, body(350));

        assertThat(second.statusCode()).isEqualTo(409);
        assertThat(second.headers().firstValue("Retry-After")).hasValue("1");
        assertThat(ApiClient.json(second).get("code").asString()).isEqualTo("IDEMPOTENCY_KEY_IN_PROGRESS");
        assertThat(first.get().statusCode()).isEqualTo(201);
    }

    @Test
    void oneKeySpaceAcrossOperations() {
        String createKey = UUID.randomUUID().toString();
        String id = ApiClient.json(pay(createKey, body(350))).get("id").asString();
        String captureKey = UUID.randomUUID().toString();
        action(id, "capture", captureKey);

        assertThat(action(id, "capture", createKey).statusCode()).isEqualTo(422);
        assertThat(action(id, "cancel", captureKey).statusCode()).isEqualTo(422);
        assertThat(pay(captureKey, body(350)).statusCode()).isEqualTo(422);
        HttpResponse<String> replay = action(id, "capture", captureKey);
        assertThat(replay.headers().firstValue("Idempotent-Replayed")).hasValue("true");
        assertThat(api.post("/v1/payments/" + id + "/cancel").bearer(key).send().statusCode())
                .isEqualTo(400);
    }

    @Test
    void unknownFieldsAreRefused() {
        HttpResponse<String> misspelled = pay(
                UUID.randomUUID().toString(),
                body(350).replace("\"expYear\": 2029", "\"expYear\": 2029, \"cvc\": \"123\""));
        assertThat(misspelled.statusCode()).isEqualTo(400);
        assertThat(NETWORK.received).isEmpty();
    }

    @Test
    void aMalformedAnswerIsNoAnswer() {
        NETWORK.mode = FakeNetwork.Mode.MALFORMED;
        assertThat(ApiClient.json(pay(UUID.randomUUID().toString(), body(350)))
                        .get("status")
                        .asString())
                .isEqualTo("FAILED");
        assertThat(outbox.runOnce()).isEqualTo(1);
    }

    @Test
    void aPaymentNeverConcludedIsFailedAndReversed() {
        JsonNode payment = ApiClient.json(pay(UUID.randomUUID().toString(), body(350)));
        // As if the processor had died mid-call: back to RECEIVED, and old.
        jdbc.update(
                """
                UPDATE payments SET status = 'RECEIVED', response_code = NULL, authorization_code = NULL,
                    created_at = now() - interval '10 minutes'
                WHERE id = ?
                """,
                dev.fourparty.processor.web.PublicId.decode(
                                "pay", payment.get("id").asString())
                        .orElseThrow());
        assertThat(outbox.runOnce()).isEqualTo(1);
        assertThat(ApiClient.json(get(payment.get("id").asString()))
                        .get("status")
                        .asString())
                .isEqualTo("FAILED");
    }

    @Test
    void aRetryIsReplayedAndNeverAuthorizesTwice() {
        String idempotencyKey = UUID.randomUUID().toString();
        HttpResponse<String> first = pay(idempotencyKey, body(350));
        HttpResponse<String> again = pay(idempotencyKey, body(350));
        HttpResponse<String> different = pay(idempotencyKey, body(351));

        assertThat(first.statusCode()).isEqualTo(201);
        assertThat(again.statusCode()).isEqualTo(201);
        assertThat(again.headers().firstValue("Idempotent-Replayed")).hasValue("true");
        assertThat(ApiClient.json(again).get("id").asString())
                .isEqualTo(ApiClient.json(first).get("id").asString());
        assertThat(NETWORK.authorizations()).hasSize(1);
        assertThat(different.statusCode()).isEqualTo(422);
        assertThat(ApiClient.json(different).get("code").asString()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
    }

    @Test
    void concurrentRetriesAuthorizeOnce() throws Exception {
        NETWORK.mode = FakeNetwork.Mode.SLOW;
        NETWORK.slowMillis = 200;
        String idempotencyKey = UUID.randomUUID().toString();
        List<CompletableFuture<Integer>> futures = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            futures.add(CompletableFuture.supplyAsync(
                    () -> pay(idempotencyKey, body(350)).statusCode()));
        }
        for (CompletableFuture<Integer> future : futures) {
            assertThat(future.get()).isIn(201, 409);
        }
        assertThat(NETWORK.authorizations()).hasSize(1);
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM payments WHERE idempotency_key = ?", Long.class, idempotencyKey))
                .isEqualTo(1);
    }

    @Test
    void capturesOrCancelsAnAuthorizedPaymentOnce() {
        String captured = ApiClient.json(pay(UUID.randomUUID().toString(), body(350)))
                .get("id")
                .asString();
        String cancelled = ApiClient.json(pay(UUID.randomUUID().toString(), body(450)))
                .get("id")
                .asString();
        String captureKey = UUID.randomUUID().toString();

        assertThat(ApiClient.json(action(captured, "capture", captureKey))
                        .get("status")
                        .asString())
                .isEqualTo("CAPTURED");
        assertThat(action(captured, "capture", captureKey).statusCode()).isEqualTo(200);
        HttpResponse<String> cancelCaptured =
                action(captured, "cancel", UUID.randomUUID().toString());
        assertThat(cancelCaptured.statusCode()).isEqualTo(409);
        assertThat(ApiClient.json(cancelCaptured).get("code").asString()).isEqualTo("INVALID_TRANSITION");

        assertThat(ApiClient.json(action(cancelled, "cancel", UUID.randomUUID().toString()))
                        .get("status")
                        .asString())
                .isEqualTo("CANCELLED");
        assertThat(outbox.runOnce()).isEqualTo(1);
        assertThat(NETWORK.reversals().getFirst().body().get("reason").asString())
                .isEqualTo("CANCELLED");
        assertThat(events(ApiClient.json(get(cancelled)))).containsExactly("RECEIVED", "AUTHORIZED", "CANCELLED");
    }

    @Test
    void aDeclinedPaymentCantBeCaptured() {
        NETWORK.mode = FakeNetwork.Mode.DECLINE_51;
        String id = ApiClient.json(pay(UUID.randomUUID().toString(), body(350)))
                .get("id")
                .asString();
        assertThat(action(id, "capture", UUID.randomUUID().toString()).statusCode())
                .isEqualTo(409);
    }

    @Test
    void validatesTheRequest() {
        HttpResponse<String> noKey =
                api.post("/v1/payments").bearer(key).body(body(350)).send();
        HttpResponse<String> badLuhn =
                pay(UUID.randomUUID().toString(), body(350).replace(CARD, "4895370000000016"));
        HttpResponse<String> onlineWithoutCvv =
                pay(UUID.randomUUID().toString(), body(350).replace("CONTACTLESS", "ECOMMERCE"));
        HttpResponse<String> zero = pay(UUID.randomUUID().toString(), body(0));

        assertThat(ApiClient.json(noKey).get("code").asString()).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        assertThat(badLuhn.statusCode()).isEqualTo(400);
        assertThat(onlineWithoutCvv.statusCode()).isEqualTo(400);
        assertThat(zero.statusCode()).isEqualTo(400);
        assertThat(NETWORK.received).isEmpty();
    }

    @Test
    void merchantsSeeOnlyTheirOwnPayments() {
        String id = ApiClient.json(pay(UUID.randomUUID().toString(), body(350)))
                .get("id")
                .asString();
        String other = "shop-" + ThreadLocalRandom.current().nextInt(1_000_000_000);
        api.put("/admin/v1/merchants/" + other).bearer(OPERATOR_KEY).body("""
                        {"name": "Other", "mcc": "5411", "city": "Porto", "country": "PT"}
                        """).send();
        String otherKey = ApiClient.json(api.put("/admin/v1/merchants/" + other + "/api-keys/till")
                        .bearer(OPERATOR_KEY)
                        .send())
                .get("key")
                .asString();

        assertThat(api.get("/v1/payments/" + id).bearer(otherKey).send().statusCode())
                .isEqualTo(404);
        assertThat(ApiClient.json(api.get("/v1/payments").bearer(otherKey).send())
                        .get("data"))
                .isEmpty();
        assertThat(ApiClient.json(api.get("/v1/payments").bearer(key).send()).get("data"))
                .hasSize(1);
    }

    // --- Helpers.

    private static String body(long amountMinor) {
        return """
                {"amount": {"amountMinor": %d, "currency": "EUR"},
                 "card": {"number": "%s", "expMonth": 12, "expYear": 2029},
                 "entryMode": "CONTACTLESS", "reference": "order-1"}
                """.formatted(amountMinor, CARD);
    }

    private HttpResponse<String> pay(String idempotencyKey, String body) {
        return api.post("/v1/payments")
                .bearer(key)
                .idempotencyKey(idempotencyKey)
                .body(body)
                .send();
    }

    private HttpResponse<String> get(String id) {
        return api.get("/v1/payments/" + id).bearer(key).send();
    }

    private HttpResponse<String> action(String id, String action, String idempotencyKey) {
        return api.post("/v1/payments/" + id + "/" + action)
                .bearer(key)
                .idempotencyKey(idempotencyKey)
                .send();
    }

    private List<String> events(JsonNode payment) {
        UUID id = dev.fourparty.processor.web.PublicId.decode(
                        "pay", payment.get("id").asString())
                .orElseThrow();
        return jdbc.queryForList(
                "SELECT to_status FROM payment_events WHERE payment_id = ? ORDER BY created_at, id", String.class, id);
    }
}
