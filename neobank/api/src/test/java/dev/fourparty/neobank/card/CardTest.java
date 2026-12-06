package dev.fourparty.neobank.card;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.neobank.ApiClient;
import dev.fourparty.neobank.IntegrationTest;
import dev.fourparty.neobank.TestUsers;
import dev.fourparty.neobank.web.PublicId;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;

/** Issued cards (N3 design; ADR 0018). Every response is checked against the spec. */
@IntegrationTest
class CardTest {

    @LocalServerPort
    int port;

    @Autowired
    TestUsers users;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    CardSecrets secrets;

    ApiClient api;
    TestUsers.CreatedUser user;

    @BeforeEach
    void setUp() {
        api = new ApiClient(port);
        user = users.active(api);
    }

    @Test
    void issuesAnActiveCardWithDefaultsAndNoNumberInTheResponse() {
        HttpResponse<String> response = issue("Online shopping", key());

        assertThat(response.statusCode()).isEqualTo(201);
        JsonNode card = ApiClient.json(response);
        assertThat(card.get("id").asString()).startsWith("crd_");
        assertThat(card.get("name").asString()).isEqualTo("Online shopping");
        assertThat(card.get("status").asString()).isEqualTo("ACTIVE");
        assertThat(card.get("limits").get("perPaymentMinor").asLong()).isEqualTo(100_000);
        assertThat(card.get("limits").get("dailyMinor").asLong()).isEqualTo(200_000);
        assertThat(card.get("blockedCategories")).isEmpty();
        assertThat(card.has("number")).isFalse();
        assertThat(card.has("cvv")).isFalse();
    }

    @Test
    void detailsGiveAValidNumberInOurBinAndAThreeDigitCode() {
        JsonNode card = ApiClient.json(issue("Main", key()));
        HttpResponse<String> response = details(card.get("id").asString());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Cache-Control"))
                .hasValueSatisfying(v -> assertThat(v).contains("no-store"));
        JsonNode secret = ApiClient.json(response);
        String number = secret.get("number").asString();
        assertThat(number)
                .hasSize(16)
                .startsWith("489537")
                .endsWith(card.get("last4").asString());
        assertThat(luhnValid(number)).isTrue();
        assertThat(secret.get("cvv").asString()).matches("[0-9]{3}");
        // Derived, so the same every time.
        assertThat(ApiClient.json(details(card.get("id").asString())).get("cvv").asString())
                .isEqualTo(secret.get("cvv").asString());
    }

    @Test
    void theNumberIsOnlyInTheDatabaseEncryptedAndItsHashMatches() {
        String id = ApiClient.json(issue("Main", key())).get("id").asString();
        String number = ApiClient.json(details(id)).get("number").asString();

        List<String> tables = jdbc.queryForList(
                "SELECT table_name FROM information_schema.tables WHERE table_schema = 'public' AND table_type = 'BASE TABLE'",
                String.class);
        for (String table : tables) {
            Integer rows = jdbc.queryForObject(
                    "SELECT count(*) FROM \"" + table + "\" t WHERE t::text LIKE ?", Integer.class, "%" + number + "%");
            assertThat(rows).as("rows in %s holding the card number", table).isZero();
        }
        String hash = jdbc.queryForObject(
                "SELECT pan_hash FROM cards WHERE id = ?",
                String.class,
                PublicId.decode(PublicId.ISSUED_CARD, id).orElseThrow());
        assertThat(hash).isEqualTo(secrets.hash(number));
    }

    @Test
    void atMostThreeOpenCardsAndARepeatedKeyIssuesOnce() {
        String key = key();
        String first = ApiClient.json(issue("One", key)).get("id").asString();
        HttpResponse<String> again = issue("One", key);
        assertThat(ApiClient.json(again).get("id").asString()).isEqualTo(first);
        assertThat(again.headers().firstValue("Idempotent-Replayed")).hasValue("true");

        issue("Two", key());
        issue("Three", key());
        assertThat(code(issue("Four", key()))).isEqualTo("TOO_MANY_CARDS");

        // A cancelled card frees its place.
        assertThat(api.delete("/v1/cards/" + first).bearer(user.token()).send().statusCode())
                .isEqualTo(204);
        assertThat(issue("Four", key()).statusCode()).isEqualTo(201);
    }

    @Test
    void freezesAndUnfreezesAndRepeatingIsHarmless() {
        String id = ApiClient.json(issue("Main", key())).get("id").asString();

        assertThat(ApiClient.json(patch(id, "{\"status\": \"FROZEN\"}"))
                        .get("status")
                        .asString())
                .isEqualTo("FROZEN");
        assertThat(ApiClient.json(patch(id, "{\"status\": \"FROZEN\"}"))
                        .get("status")
                        .asString())
                .isEqualTo("FROZEN");
        assertThat(ApiClient.json(patch(id, "{\"status\": \"ACTIVE\"}"))
                        .get("status")
                        .asString())
                .isEqualTo("ACTIVE");
        assertThat(code(patch(id, "{\"status\": \"CANCELLED\"}"))).isEqualTo("VALIDATION_FAILED");
    }

    @Test
    void setsLimitsWithinTheBankMaximumsAndBlocksCategories() {
        String id = ApiClient.json(issue("Main", key())).get("id").asString();

        JsonNode card = ApiClient.json(patch(id, """
                {"name": "Travel", "limits": {"perPaymentMinor": 50000, "dailyMinor": 80000},
                 "blockedCategories": ["GAMBLING", "CASH", "GAMBLING"]}
                """));
        assertThat(card.get("name").asString()).isEqualTo("Travel");
        assertThat(card.get("limits").get("perPaymentMinor").asLong()).isEqualTo(50_000);
        assertThat(card.get("blockedCategories").toString()).isEqualTo("[\"GAMBLING\",\"CASH\"]");

        assertThat(code(patch(id, "{\"limits\": {\"perPaymentMinor\": 500001}}")))
                .isEqualTo("LIMIT_OUT_OF_RANGE");
        assertThat(code(patch(id, "{\"limits\": {\"dailyMinor\": 0}}"))).isEqualTo("LIMIT_OUT_OF_RANGE");
        assertThat(code(patch(id, "{\"limits\": {\"perPaymentMinor\": 90000}}")))
                .isEqualTo("LIMIT_OUT_OF_RANGE");
        assertThat(code(patch(id, "{\"name\": \" \"}"))).isEqualTo("VALIDATION_FAILED");
        // Only the given fields change.
        assertThat(ApiClient.json(patch(id, "{\"blockedCategories\": []}"))
                        .get("name")
                        .asString())
                .isEqualTo("Travel");
    }

    @Test
    void aPatchAppliesWholeOrNotAtAll() {
        String id = ApiClient.json(issue("Main", key())).get("id").asString();

        assertThat(code(patch(id, "{\"status\": \"FROZEN\", \"limits\": {\"perPaymentMinor\": 999999999}}")))
                .isEqualTo("LIMIT_OUT_OF_RANGE");

        JsonNode card =
                ApiClient.json(api.get("/v1/cards/" + id).bearer(user.token()).send());
        assertThat(card.get("status").asString()).isEqualTo("ACTIVE");
    }

    @Test
    void concurrentPatchesOfDifferentFieldsBothSurvive() throws Exception {
        String id = ApiClient.json(issue("Main", key())).get("id").asString();

        for (int round = 0; round < 10; round++) {
            String name = "Name " + round;
            long limit = 10_000 + round;
            var first =
                    java.util.concurrent.CompletableFuture.supplyAsync(() -> patch(id, "{\"name\": \"" + name + "\"}"));
            var second = java.util.concurrent.CompletableFuture.supplyAsync(
                    () -> patch(id, "{\"limits\": {\"perPaymentMinor\": " + limit + "}}"));
            assertThat(first.get().statusCode()).isEqualTo(200);
            assertThat(second.get().statusCode()).isEqualTo(200);

            JsonNode card = ApiClient.json(
                    api.get("/v1/cards/" + id).bearer(user.token()).send());
            assertThat(card.get("name").asString()).isEqualTo(name);
            assertThat(card.get("limits").get("perPaymentMinor").asLong()).isEqualTo(limit);
        }
    }

    @Test
    void aCancelledCardCantBeChangedOrRevealed() {
        String id = ApiClient.json(issue("Main", key())).get("id").asString();

        assertThat(api.delete("/v1/cards/" + id).bearer(user.token()).send().statusCode())
                .isEqualTo(204);
        assertThat(api.delete("/v1/cards/" + id).bearer(user.token()).send().statusCode())
                .isEqualTo(204);

        assertThat(code(patch(id, "{\"status\": \"ACTIVE\"}"))).isEqualTo("CARD_CANCELLED");
        assertThat(code(details(id))).isEqualTo("CARD_CANCELLED");
        assertThat(ApiClient.json(api.get("/v1/cards").bearer(user.token()).send())
                        .get("data"))
                .isEmpty();
        assertThat(ApiClient.json(
                                api.get("/v1/cards/" + id).bearer(user.token()).send())
                        .get("status")
                        .asString())
                .isEqualTo("CANCELLED");
    }

    @Test
    void someoneElsesCardIsNotFound() {
        String id = ApiClient.json(issue("Main", key())).get("id").asString();
        TestUsers.CreatedUser other = users.active(api);

        assertThat(api.get("/v1/cards/" + id + "/details")
                        .bearer(other.token())
                        .send()
                        .statusCode())
                .isEqualTo(404);
        assertThat(api.delete("/v1/cards/" + id).bearer(other.token()).send().statusCode())
                .isEqualTo(404);
    }

    @Test
    void closingTheUserCancelsTheirCards() {
        String id = ApiClient.json(issue("Main", key())).get("id").asString();

        HttpResponse<String> close = api.post("/v1/users/me/close")
                .bearer(user.token())
                .idempotencyKey(key())
                .send();

        assertThat(close.statusCode()).isEqualTo(200);
        assertThat(jdbc.queryForObject(
                        "SELECT status FROM cards WHERE id = ?",
                        String.class,
                        PublicId.decode(PublicId.ISSUED_CARD, id).orElseThrow()))
                .isEqualTo("CANCELLED");
    }

    @Test
    void groupsMerchantCategoryCodes() {
        assertThat(MerchantCategory.ofMcc(7995)).isEqualTo(MerchantCategory.GAMBLING);
        assertThat(MerchantCategory.ofMcc(6011)).isEqualTo(MerchantCategory.CASH);
        assertThat(MerchantCategory.ofMcc(3005)).isEqualTo(MerchantCategory.TRAVEL);
        assertThat(MerchantCategory.ofMcc(5411)).isNull(); // groceries: in no group
    }

    private HttpResponse<String> issue(String name, String key) {
        return api.post("/v1/cards")
                .bearer(user.token())
                .idempotencyKey(key)
                .body("{\"name\": \"%s\"}".formatted(name))
                .send();
    }

    private HttpResponse<String> details(String id) {
        return api.get("/v1/cards/" + id + "/details").bearer(user.token()).send();
    }

    private HttpResponse<String> patch(String id, String body) {
        return api.patch("/v1/cards/" + id).bearer(user.token()).body(body).send();
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private static String code(HttpResponse<String> response) {
        return ApiClient.json(response).get("code").asString();
    }

    private static boolean luhnValid(String number) {
        int sum = 0;
        for (int i = 0; i < number.length(); i++) {
            int digit = number.charAt(number.length() - 1 - i) - '0';
            if (i % 2 == 1) {
                digit = digit * 2 > 9 ? digit * 2 - 9 : digit * 2;
            }
            sum += digit;
        }
        return sum % 10 == 0;
    }
}
