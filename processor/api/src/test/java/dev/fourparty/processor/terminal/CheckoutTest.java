package dev.fourparty.processor.terminal;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.processor.ApiClient;
import dev.fourparty.processor.IntegrationTest;
import dev.fourparty.processor.payment.FakeNetwork;
import java.net.http.HttpResponse;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

/**
 * The hosted checkout (PR8, ADR 0042): online sessions, mocked 3-D Secure from €30, and saved cards
 * kept as network tokens. Against a fake network; every response is checked against the specs.
 */
@IntegrationTest
class CheckoutTest {

    static final String OPERATOR_KEY = "dev-operator-key-change-me";
    static final String CARD = "4895370000000015";
    static final String CODE = "123456";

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

    ApiClient api;
    String key;

    @BeforeEach
    void setUp() {
        NETWORK.reset();
        api = new ApiClient(port);
        key = newMerchantKey();
    }

    @AfterEach
    void everyRequestMatchedTheNetworksSpec() {
        assertThat(NETWORK.specViolations).isEmpty();
    }

    record Session(String id, String token, JsonNode body) {}

    @Test
    void anOnlinePaymentUnderTheThresholdIsFrictionlessAndOnlyAuthorized() {
        Session session = online(1999, null);
        assertThat(session.body().get("channel").asString()).isEqualTo("ONLINE");

        JsonNode paid = ApiClient.json(pay(session, "a-1", card("123"), null));

        assertThat(paid.get("status").asString()).isEqualTo("COMPLETED");
        // Online, the merchant captures when it ships.
        assertThat(paid.get("payment").get("status").asString()).isEqualTo("AUTHORIZED");
        JsonNode sent = NETWORK.authorizations().getFirst().body();
        assertThat(sent.get("entryMode").asString()).isEqualTo("ECOMMERCE");
        assertThat(sent.get("cvv").asString()).isEqualTo("123");
        assertThat(payment(paid).get("authentication").asString()).isEqualTo("FRICTIONLESS");
    }

    @Test
    void fromThirtyEurosTheCardholderEntersACodeFirst() {
        Session session = online(4500, null);

        HttpResponse<String> asked = pay(session, "a-1", card("123"), null);
        assertProblem(asked, 422, "AUTHENTICATION_REQUIRED");
        assertThat(NETWORK.authorizations()).isEmpty();
        assertThat(view(session).get("attemptsLeft").asInt()).isEqualTo(5);

        assertProblem(pay(session, "a-1", card("123"), "000000"), 422, "AUTHENTICATION_FAILED");
        assertThat(view(session).get("attemptsLeft").asInt()).isEqualTo(4);
        assertThat(NETWORK.authorizations()).isEmpty();

        JsonNode paid = ApiClient.json(pay(session, "a-1", card("123"), CODE));
        assertThat(paid.get("status").asString()).isEqualTo("COMPLETED");
        assertThat(payment(paid).get("authentication").asString()).isEqualTo("CHALLENGED");

        // The same attempt again is a replay: no second code needed, nothing sent twice.
        HttpResponse<String> again = pay(session, "a-1", card("123"), null);
        assertThat(again.statusCode()).isEqualTo(201);
        assertThat(again.headers().firstValue("Idempotent-Replayed")).hasValue("true");
        assertThat(NETWORK.authorizations()).hasSize(1);
    }

    @Test
    void wrongCodesUseUpTheSessionsAttempts() {
        Session session = online(4500, null);
        for (int i = 0; i < 5; i++) {
            assertProblem(pay(session, "a-" + i, card("123"), "000000"), 422, "AUTHENTICATION_FAILED");
        }
        assertThat(view(session).get("status").asString()).isEqualTo("CLOSED");
        assertProblem(pay(session, "a-9", card("123"), CODE), 409, "SESSION_CLOSED");
        assertProblem(pay(session, "a-10", card("123"), "000000"), 409, "SESSION_CLOSED");
        assertThat(NETWORK.authorizations()).isEmpty();
    }

    @Test
    void eachChannelTakesOnlyItsOwnWayToPay() {
        Session online = online(1999, "cust-1");
        assertProblem(payRaw(online, "a-1", """
                {"card": {"number": "%s", "expMonth": 12, "expYear": 2029, "cvv": "123"}, "entryMode": "CONTACTLESS"}
                """.formatted(CARD)), 400, "VALIDATION_FAILED");
        assertProblem(payRaw(online, "a-2", """
                {"card": {"number": "%s", "expMonth": 12, "expYear": 2029}, "entryMode": "ECOMMERCE"}
                """.formatted(CARD)), 400, "VALIDATION_FAILED");
        assertProblem(payRaw(online, "a-3", """
                {"card": {"number": "4999990000000016", "expMonth": 12, "expYear": 2029, "cvv": "123"},
                 "entryMode": "ECOMMERCE"}
                """), 400, "VALIDATION_FAILED");
        assertProblem(payRaw(online, "a-4", """
                {"entryMode": "ECOMMERCE"}
                """), 400, "VALIDATION_FAILED");

        Session inPerson = create(null, 1999, null);
        assertProblem(pay(inPerson, "a-5", card("123"), null), 400, "VALIDATION_FAILED");
        assertProblem(payRaw(inPerson, "a-6", """
                {"card": {"number": "%s", "expMonth": 12, "expYear": 2029}, "entryMode": "CONTACTLESS",
                 "saveCard": true}
                """.formatted(CARD)), 400, "VALIDATION_FAILED");
        assertProblem(createRaw("IN_PERSON", 1999, "cust-1"), 400, "VALIDATION_FAILED");
        // A token typed into the payments API would pay with another merchant's saved card.
        assertProblem(
                api.post("/v1/payments")
                        .bearer(key)
                        .idempotencyKey(UUID.randomUUID().toString())
                        .body("""
                {"amount": {"amountMinor": 100, "currency": "EUR"},
                 "card": {"number": "4999990000000016", "expMonth": 12, "expYear": 2029, "cvv": "123"},
                 "entryMode": "ECOMMERCE"}
                """)
                        .send(),
                400,
                "VALIDATION_FAILED");
        assertThat(NETWORK.authorizations()).isEmpty();
    }

    @Test
    void aSavedCardIsItsNetworkTokenAndPaysOnlyForItsCustomer() {
        Session first = online(1999, "cust-1");
        assertThat(view(first).get("savedCards")).isEmpty();
        JsonNode paid = ApiClient.json(payRaw(first, "a-1", """
                {"card": {"number": "%s", "expMonth": 12, "expYear": 2029, "cvv": "123"}, "entryMode": "ECOMMERCE",
                 "saveCard": true}
                """.formatted(CARD)));
        assertThat(paid.get("status").asString()).isEqualTo("COMPLETED");
        JsonNode saved = paid.get("savedCards").get(0);
        assertThat(saved.get("last4").asString()).isEqualTo("0015");
        assertThat(saved.toString()).doesNotContain("499999");
        JsonNode tokenRequest = NETWORK.tokenRequests().getFirst().body();
        assertThat(tokenRequest.get("requestId").asString()).startsWith("pay-");
        assertThat(tokenRequest.get("pan").asString()).isEqualTo(CARD);

        // Next time: the same customer pays with it, no card number and no security code.
        Session next = online(2500, "cust-1");
        String cardId = view(next).get("savedCards").get(0).get("id").asString();
        JsonNode again = ApiClient.json(payRaw(next, "b-1", """
                {"savedCardId": "%s", "entryMode": "ECOMMERCE"}
                """.formatted(cardId)));
        assertThat(again.get("status").asString()).isEqualTo("COMPLETED");
        JsonNode sent = NETWORK.authorizations().getLast().body();
        assertThat(sent.get("pan").asString()).startsWith("499999").endsWith("0015");
        assertThat(sent.has("cvv")).isFalse();

        // Not another customer's, nor in another merchant's checkout.
        assertProblem(payRaw(online(2500, "cust-2"), "c-1", """
                {"savedCardId": "%s", "entryMode": "ECOMMERCE"}
                """.formatted(cardId)), 400, "VALIDATION_FAILED");
        assertThat(ApiClient.json(api.get("/v1/saved-cards?customerRef=cust-1")
                                .bearer(newMerchantKey())
                                .send())
                        .get("data"))
                .isEmpty();

        // Deleted, it is gone from the list, from the checkout and at the network.
        assertThat(ApiClient.json(api.get("/v1/saved-cards?customerRef=cust-1")
                                .bearer(key)
                                .send())
                        .get("data"))
                .hasSize(1);
        HttpResponse<String> deleted =
                api.delete("/v1/saved-cards/" + cardId).bearer(key).send();
        assertThat(ApiClient.json(deleted).get("status").asString()).isEqualTo("DELETED");
        assertThat(api.delete("/v1/saved-cards/" + cardId).bearer(key).send().statusCode())
                .isEqualTo(200);
        assertThat(NETWORK.tokenRequests().stream()
                        .filter(r -> r.path().contains("ntk_"))
                        .count())
                .isEqualTo(1);
        Session later = online(2500, "cust-1");
        assertThat(view(later).get("savedCards")).isEmpty();
        assertProblem(payRaw(later, "d-1", """
                {"savedCardId": "%s", "entryMode": "ECOMMERCE"}
                """.formatted(cardId)), 400, "VALIDATION_FAILED");
    }

    @Test
    void aRetryReplaysEvenAfterTheSavedCardWasDeletedAndKeepsItsSaveChoice() {
        Session first = online(1999, "cust-1");
        String typed = """
                {"card": {"number": "%s", "expMonth": 12, "expYear": 2029, "cvv": "123"}, "entryMode": "ECOMMERCE"%s}
                """;
        ApiClient.json(payRaw(first, "a-1", typed.formatted(CARD, ", \"saveCard\": true")));
        // The same attempt can't change its mind about saving the card.
        assertProblem(payRaw(first, "a-1", typed.formatted(CARD, "")), 422, "IDEMPOTENCY_KEY_REUSED");

        Session next = online(4500, "cust-1");
        String cardId = view(next).get("savedCards").get(0).get("id").asString();
        String saved = """
                {"savedCardId": "%s", "entryMode": "ECOMMERCE", "challengeCode": "%s"}
                """.formatted(cardId, CODE);
        assertThat(ApiClient.json(payRaw(next, "b-1", saved)).get("status").asString())
                .isEqualTo("COMPLETED");
        api.delete("/v1/saved-cards/" + cardId).bearer(key).send();

        // The reply was lost; the page retries after the card was deleted: the same answer, not a 400.
        HttpResponse<String> again = payRaw(next, "b-1", """
                {"savedCardId": "%s", "entryMode": "ECOMMERCE"}
                """.formatted(cardId));
        assertThat(again.statusCode()).as(again.body()).isEqualTo(201);
        assertThat(again.headers().firstValue("Idempotent-Replayed")).hasValue("true");
        assertThat(NETWORK.authorizations()).hasSize(2);
    }

    @Test
    void ifTheNetworkCantTokenizeThePaymentStandsAndARetrySavesIt() {
        Session session = online(1999, "cust-1");
        NETWORK.tokensDown = true;
        String body = """
                {"card": {"number": "%s", "expMonth": 12, "expYear": 2029, "cvv": "123"}, "entryMode": "ECOMMERCE",
                 "saveCard": true}
                """.formatted(CARD);

        JsonNode paid = ApiClient.json(payRaw(session, "a-1", body));
        assertThat(paid.get("status").asString()).isEqualTo("COMPLETED");
        assertThat(paid.get("savedCards")).isEmpty();

        NETWORK.tokensDown = false;
        JsonNode replayed = ApiClient.json(payRaw(session, "a-1", body));
        assertThat(replayed.get("savedCards")).hasSize(1);
        assertThat(NETWORK.authorizations()).hasSize(1);
    }

    // --- Helpers

    private Session online(long amountMinor, String customerRef) {
        return create("ONLINE", amountMinor, customerRef);
    }

    private Session create(String channel, long amountMinor, String customerRef) {
        HttpResponse<String> response = createRaw(channel, amountMinor, customerRef);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        JsonNode body = ApiClient.json(response);
        String url = body.get("url").asString();
        return new Session(body.get("id").asString(), url.substring(url.indexOf('#') + 1), body);
    }

    private HttpResponse<String> createRaw(String channel, long amountMinor, String customerRef) {
        return api.post("/v1/terminal-sessions")
                .bearer(key)
                .idempotencyKey(UUID.randomUUID().toString())
                .body("""
                        {"amount": {"amountMinor": %d, "currency": "EUR"}, "reference": "order-7"%s%s}
                        """.formatted(
                                amountMinor,
                                channel == null ? "" : ", \"channel\": \"" + channel + "\"",
                                customerRef == null ? "" : ", \"customerRef\": \"" + customerRef + "\""))
                .send();
    }

    private static String card(String cvv) {
        return """
                "card": {"number": "%s", "expMonth": 12, "expYear": 2029, "cvv": "%s"}, "entryMode": "ECOMMERCE"
                """.formatted(CARD, cvv).strip();
    }

    private HttpResponse<String> pay(Session session, String attempt, String card, String code) {
        return payRaw(
                session, attempt, "{" + card + (code == null ? "" : ", \"challengeCode\": \"" + code + "\"") + "}");
    }

    private HttpResponse<String> payRaw(Session session, String attempt, String body) {
        return api.post("/terminal/v1/sessions/" + session.id() + "/payments")
                .bearer(session.token())
                .idempotencyKey(attempt)
                .body(body)
                .send();
    }

    private JsonNode view(Session session) {
        return ApiClient.json(api.get("/terminal/v1/sessions/" + session.id())
                .bearer(session.token())
                .send());
    }

    private JsonNode payment(JsonNode session) {
        return ApiClient.json(
                api.get("/v1/payments/" + session.get("payment").get("id").asString())
                        .bearer(key)
                        .send());
    }

    private String newMerchantKey() {
        String code = "shop-" + ThreadLocalRandom.current().nextInt(1_000_000_000);
        api.put("/admin/v1/merchants/" + code).bearer(OPERATOR_KEY).body("""
                        {"name": "Online Shop", "mcc": "5732", "city": "Lisboa", "country": "PT"}
                        """).send();
        return ApiClient.json(api.put("/admin/v1/merchants/" + code + "/api-keys/web")
                        .bearer(OPERATOR_KEY)
                        .send())
                .get("key")
                .asString();
    }

    private static void assertProblem(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(ApiClient.json(response).get("code").asString()).isEqualTo(code);
    }
}
