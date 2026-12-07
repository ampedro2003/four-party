package dev.fourparty.processor.terminal;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.processor.ApiClient;
import dev.fourparty.processor.IntegrationTest;
import dev.fourparty.processor.payment.FakeNetwork;
import dev.fourparty.processor.web.PublicId;
import java.net.http.HttpResponse;
import java.time.Instant;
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

/** Hosted terminal sessions (ADR 0026) end to end against a fake network, checked against the specs. */
@IntegrationTest
class TerminalTest {

    static final String OPERATOR_KEY = "dev-operator-key-change-me";
    static final String CARD = "4895370000000015";
    static final String OTHER_CARD = "4895370000000023";

    static final FakeNetwork NETWORK = new FakeNetwork();

    @DynamicPropertySource
    static void network(DynamicPropertyRegistry registry) {
        registry.add("processor.network.url", NETWORK::url);
    }

    @AfterAll
    static void stopNetwork() {
        NETWORK.close();
    }

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    TerminalRepository sessions;

    ApiClient api;
    String key;

    @BeforeEach
    void setUp() {
        NETWORK.reset();
        api = new ApiClient(port);
        key = newMerchantKey();
    }

    private String newMerchantKey() {
        String code = "shop-" + ThreadLocalRandom.current().nextInt(1_000_000_000);
        api.put("/admin/v1/merchants/" + code).bearer(OPERATOR_KEY).body("""
                        {"name": "Coffee Corner", "mcc": "5814", "city": "Lisboa", "country": "PT"}
                        """).send();
        return ApiClient.json(api.put("/admin/v1/merchants/" + code + "/api-keys/till")
                        .bearer(OPERATOR_KEY)
                        .send())
                .get("key")
                .asString();
    }

    @AfterEach
    void everyRequestMatchedTheNetworksSpec() {
        assertThat(NETWORK.specViolations).isEmpty();
    }

    record Session(String id, String token, JsonNode body) {}

    @Test
    void aSessionIsPaidOnTheTerminalAndTheMerchantSeesIt() {
        Session session = create(350);
        assertThat(session.body().get("status").asString()).isEqualTo("OPEN");
        assertThat(session.body().get("url").asString()).startsWith("http://localhost:5174/t/" + session.id() + "#");

        JsonNode shown = ApiClient.json(api.get("/terminal/v1/sessions/" + session.id())
                .bearer(session.token())
                .send());
        assertThat(shown.get("merchant").get("name").asString()).isEqualTo("Coffee Corner");
        assertThat(shown.get("amount").get("amountMinor").asLong()).isEqualTo(350);

        JsonNode paid = ApiClient.json(pay(session, "attempt-1", CARD));
        assertThat(paid.get("status").asString()).isEqualTo("COMPLETED");
        // Approved in person means captured at once (ADR 0031).
        assertThat(paid.get("payment").get("status").asString()).isEqualTo("CAPTURED");
        assertThat(NETWORK.authorizations().getFirst().body().get("entryMode").asString())
                .isEqualTo("CONTACTLESS");

        JsonNode merchantView = ApiClient.json(
                api.get("/v1/terminal-sessions/" + session.id()).bearer(key).send());
        assertThat(merchantView.get("status").asString()).isEqualTo("COMPLETED");
        assertThat(merchantView.get("payment").get("last4").asString()).isEqualTo("0015");
        // And it is an ordinary payment of the merchant's.
        String paymentId = merchantView.get("payment").get("id").asString();
        assertThat(api.get("/v1/payments/" + paymentId).bearer(key).send().statusCode())
                .isEqualTo(200);
    }

    @Test
    void aDeclineLeavesTheSessionOpenForAnotherCard() {
        Session session = create(350);
        NETWORK.mode = FakeNetwork.Mode.DECLINE_51;
        JsonNode declined = ApiClient.json(pay(session, "attempt-1", CARD));
        assertThat(declined.get("status").asString()).isEqualTo("OPEN");
        assertThat(declined.get("attemptsLeft").asInt()).isEqualTo(4);
        assertThat(declined.get("payment").get("declineReason").asString()).isEqualTo("INSUFFICIENT_FUNDS");

        NETWORK.mode = FakeNetwork.Mode.APPROVE;
        assertThat(ApiClient.json(pay(session, "attempt-2", CARD)).get("status").asString())
                .isEqualTo("COMPLETED");
        HttpResponse<String> again = pay(session, "attempt-3", CARD);
        assertThat(again.statusCode()).isEqualTo(409);
        assertThat(ApiClient.json(again).get("code").asString()).isEqualTo("SESSION_COMPLETED");
        assertThat(NETWORK.authorizations()).hasSize(2);
    }

    @Test
    void retryingAnAttemptNeverPaysTwice() {
        Session session = create(350);
        HttpResponse<String> first = pay(session, "attempt-1", CARD);
        HttpResponse<String> again = pay(session, "attempt-1", CARD);
        assertThat(first.statusCode()).isEqualTo(201);
        assertThat(again.statusCode()).isEqualTo(201);
        assertThat(ApiClient.json(again).get("status").asString()).isEqualTo("COMPLETED");
        assertThat(again.headers().firstValue("Idempotent-Replayed")).hasValue("true");
        assertThat(first.headers().firstValue("Idempotent-Replayed")).isEmpty();
        assertThat(NETWORK.authorizations()).hasSize(1);
    }

    @Test
    void anAttemptKeyCantBeReusedForAnotherCard() {
        Session session = create(350);
        NETWORK.mode = FakeNetwork.Mode.DECLINE_51;
        pay(session, "attempt-1", CARD);
        HttpResponse<String> otherCard = pay(session, "attempt-1", OTHER_CARD);
        assertThat(otherCard.statusCode()).isEqualTo(422);
        assertThat(ApiClient.json(otherCard).get("code").asString()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        assertThat(NETWORK.authorizations()).hasSize(1);
    }

    @Test
    void anInvalidCardNumberIsRefusedBeforeTheNetwork() {
        Session session = create(350);
        HttpResponse<String> bad = pay(session, "attempt-1", "4895370000000016");
        assertThat(bad.statusCode()).isEqualTo(400);
        assertThat(ApiClient.json(bad).get("code").asString()).isEqualTo("VALIDATION_FAILED");
        assertThat(NETWORK.received).isEmpty();
    }

    @Test
    void anUnknownOutcomeIsReversedAndTheSessionTakesAnotherAttempt() {
        Session session = create(350);
        NETWORK.mode = FakeNetwork.Mode.ERROR;
        JsonNode failed = ApiClient.json(pay(session, "attempt-1", CARD));
        assertThat(failed.get("status").asString()).isEqualTo("OPEN");
        assertThat(failed.get("attemptsLeft").asInt()).isEqualTo(4);
        assertThat(failed.get("payment").get("status").asString()).isEqualTo("FAILED");
        UUID paymentId = PublicId.decode("pay", failed.get("payment").get("id").asString())
                .orElseThrow();
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM network_reversal_outbox WHERE payment_id = ?", Integer.class, paymentId))
                .isEqualTo(1);
    }

    @Test
    void aStaleAttemptCantFinishTheSessionAnotherAttemptHolds() {
        Session session = create(350);
        UUID id = sessionUuid(session);
        jdbc.update(
                "UPDATE terminal_sessions SET status = 'PAYING', paying_key = 'newer', attempts = 2 WHERE id = ?", id);
        assertThat(sessions.finishPaying(id, "older", UUID.randomUUID(), false, Instant.now()))
                .isFalse();
        assertThat(sessions.abandonPaying(id, "older", Instant.now())).isFalse();
        assertThat(sessions.find(id).orElseThrow().status()).isEqualTo("PAYING");
        assertThat(sessions.find(id).orElseThrow().payingKey()).isEqualTo("newer");
    }

    @Test
    void aSessionStuckPayingWithNoPaymentOpensAgain() {
        Session session = create(350);
        UUID id = sessionUuid(session);
        jdbc.update(
                "UPDATE terminal_sessions SET status = 'PAYING', paying_key = 'died', attempts = 1 WHERE id = ?", id);
        // Recently claimed: the attempt may still be on its way.
        assertThat(view(session).get("status").asString()).isEqualTo("PAYING");

        jdbc.update("UPDATE terminal_sessions SET updated_at = now() - interval '3 minutes' WHERE id = ?", id);
        JsonNode reopened = view(session);
        assertThat(reopened.get("status").asString()).isEqualTo("OPEN");
        assertThat(reopened.get("attemptsLeft").asInt()).isEqualTo(5);
        assertThat(ApiClient.json(pay(session, "attempt-2", CARD)).get("status").asString())
                .isEqualTo("COMPLETED");
    }

    @Test
    void anExpiredSessionReadsClosed() {
        Session session = create(350);
        jdbc.update(
                "UPDATE terminal_sessions SET expires_at = now() - interval '1 second' WHERE id = ?",
                sessionUuid(session));
        JsonNode merchantView = ApiClient.json(
                api.get("/v1/terminal-sessions/" + session.id()).bearer(key).send());
        assertThat(merchantView.get("status").asString()).isEqualTo("CLOSED");
        assertThat(ApiClient.json(pay(session, "attempt-1", CARD)).get("code").asString())
                .isEqualTo("SESSION_EXPIRED");
    }

    @Test
    void merchantsSeeOnlyTheirOwnSessionsAndCantUseTerminalKeys() {
        Session session = create(350);
        String otherKey = newMerchantKey();
        assertThat(api.get("/v1/terminal-sessions/" + session.id())
                        .bearer(otherKey)
                        .send()
                        .statusCode())
                .isEqualTo(404);
        HttpResponse<String> reserved = api.post("/v1/payments")
                .bearer(key)
                .idempotencyKey("ts-" + UUID.randomUUID())
                .body("""
                        {"amount": {"amountMinor": 350, "currency": "EUR"},
                         "card": {"number": "%s", "expMonth": 12, "expYear": 2029}, "entryMode": "CHIP"}
                        """.formatted(CARD))
                .send();
        assertThat(reserved.statusCode()).isEqualTo(400);
        assertThat(ApiClient.json(reserved).get("code").asString()).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        assertThat(NETWORK.received).isEmpty();
    }

    @Test
    void twoAttemptsAtOnceOnlyOneReachesTheNetwork() throws Exception {
        Session session = create(350);
        NETWORK.mode = FakeNetwork.Mode.SLOW;
        NETWORK.slowMillis = 300;
        CompletableFuture<HttpResponse<String>> first =
                CompletableFuture.supplyAsync(() -> pay(session, "attempt-1", CARD));
        while (NETWORK.authorizations().isEmpty()) {
            Thread.onSpinWait();
        }
        HttpResponse<String> second = pay(session, "attempt-2", CARD);
        assertThat(second.statusCode()).isEqualTo(409);
        assertThat(ApiClient.json(second).get("code").asString()).isEqualTo("SESSION_BUSY");
        assertThat(ApiClient.json(first.get()).get("status").asString()).isEqualTo("COMPLETED");
        assertThat(NETWORK.authorizations()).hasSize(1);
    }

    @Test
    void theTokenOpensOnlyItsOwnSession() {
        Session mine = create(350);
        Session other = create(450);
        assertThat(api.get("/terminal/v1/sessions/" + mine.id())
                        .bearer(other.token())
                        .send()
                        .statusCode())
                .isEqualTo(401);
        assertThat(api.get("/terminal/v1/sessions/" + mine.id()).send().statusCode())
                .isEqualTo(401);
        assertThat(api.get("/terminal/v1/sessions/ts_00000000000000000000000000")
                        .bearer(mine.token())
                        .send()
                        .statusCode())
                .isEqualTo(401);
        // A merchant key is not a session token, and a session token is not a merchant key.
        assertThat(api.get("/terminal/v1/sessions/" + mine.id())
                        .bearer(key)
                        .send()
                        .statusCode())
                .isEqualTo(401);
        assertThat(api.get("/v1/merchant").bearer(mine.token()).send().statusCode())
                .isEqualTo(401);
        assertThat(NETWORK.received).isEmpty();
    }

    @Test
    void expiredAndExhaustedSessionsTakeNoPayment() {
        Session expired = create(350);
        jdbc.update(
                "UPDATE terminal_sessions SET expires_at = now() - interval '1 second' WHERE id = ?",
                PublicId.decode("ts", expired.id()).orElseThrow());
        assertThat(ApiClient.json(pay(expired, "a", CARD)).get("code").asString())
                .isEqualTo("SESSION_EXPIRED");

        Session exhausted = create(350);
        NETWORK.mode = FakeNetwork.Mode.DECLINE_51;
        for (int i = 0; i < 5; i++) {
            pay(exhausted, "attempt-" + i, CARD);
        }
        HttpResponse<String> sixth = pay(exhausted, "attempt-6", CARD);
        assertThat(ApiClient.json(sixth).get("code").asString()).isEqualTo("SESSION_CLOSED");
        assertThat(NETWORK.authorizations()).hasSize(5);
    }

    @Test
    void creatingIsIdempotent() {
        String idempotencyKey = UUID.randomUUID().toString();
        HttpResponse<String> first = createRaw(idempotencyKey, 350);
        HttpResponse<String> again = createRaw(idempotencyKey, 350);
        assertThat(again.headers().firstValue("Idempotent-Replayed")).hasValue("true");
        assertThat(ApiClient.json(again).get("url").asString())
                .isEqualTo(ApiClient.json(first).get("url").asString());
        assertThat(createRaw(idempotencyKey, 351).statusCode()).isEqualTo(422);
    }

    // --- Helpers.

    private static UUID sessionUuid(Session session) {
        return PublicId.decode("ts", session.id()).orElseThrow();
    }

    private JsonNode view(Session session) {
        return ApiClient.json(api.get("/terminal/v1/sessions/" + session.id())
                .bearer(session.token())
                .send());
    }

    private Session create(long amountMinor) {
        JsonNode body = ApiClient.json(createRaw(UUID.randomUUID().toString(), amountMinor));
        String url = body.get("url").asString();
        return new Session(body.get("id").asString(), url.substring(url.indexOf('#') + 1), body);
    }

    private HttpResponse<String> createRaw(String idempotencyKey, long amountMinor) {
        return api.post("/v1/terminal-sessions")
                .bearer(key)
                .idempotencyKey(idempotencyKey)
                .body("""
                        {"amount": {"amountMinor": %d, "currency": "EUR"}, "reference": "till-7",
                         "returnUrl": "http://localhost:5175/done"}
                        """.formatted(amountMinor))
                .send();
    }

    private HttpResponse<String> pay(Session session, String attempt, String card) {
        return api.post("/terminal/v1/sessions/" + session.id() + "/payments")
                .bearer(session.token())
                .idempotencyKey(attempt)
                .body("""
                        {"card": {"number": "%s", "expMonth": 12, "expYear": 2029}, "entryMode": "CONTACTLESS"}
                        """.formatted(card))
                .send();
    }
}
