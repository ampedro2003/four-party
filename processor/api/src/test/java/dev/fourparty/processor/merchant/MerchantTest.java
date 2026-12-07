package dev.fourparty.processor.merchant;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.processor.ApiClient;
import dev.fourparty.processor.IntegrationTest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;

/** Merchants and API keys through both APIs (PR1 design; ADR 0024), checked against the contracts. */
@IntegrationTest
class MerchantTest {

    static final String OPERATOR_KEY = "dev-operator-key-change-me";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    ApiClient api;
    String code;

    @BeforeEach
    void setUp() {
        api = new ApiClient(port);
        code = "shop-" + ThreadLocalRandom.current().nextInt(1_000_000_000);
    }

    @Test
    void onboardsAMerchantIdempotently() {
        HttpResponse<String> first = putMerchant(code, "Coffee Corner");
        HttpResponse<String> again = putMerchant(code, "Coffee Corner");
        HttpResponse<String> renamed = putMerchant(code, "Coffee Corner Baixa");

        assertThat(first.statusCode()).isEqualTo(201);
        assertThat(again.statusCode()).isEqualTo(200);
        assertThat(ApiClient.json(renamed).get("name").asString()).isEqualTo("Coffee Corner Baixa");
        assertThat(ApiClient.json(first).get("id").asString()).startsWith("mer_");
        assertThat(ApiClient.json(first).get("status").asString()).isEqualTo("ACTIVE");
    }

    @Test
    void rejectsInvalidMerchants() {
        HttpResponse<String> badMcc = api.put("/admin/v1/merchants/" + code)
                .bearer(OPERATOR_KEY)
                .body("""
                        {"name": "Shop", "mcc": "58", "city": "Lisboa", "country": "PT"}
                        """)
                .send();
        HttpResponse<String> blankName = api.put("/admin/v1/merchants/" + code)
                .bearer(OPERATOR_KEY)
                .body("""
                        {"name": "  ", "mcc": "5814", "city": "Lisboa", "country": "PT"}
                        """)
                .send();
        HttpResponse<String> badCode = api.put("/admin/v1/merchants/Bad_Code")
                .bearer(OPERATOR_KEY)
                .body("""
                        {"name": "Shop", "mcc": "5814", "city": "Lisboa", "country": "PT"}
                        """)
                .send();
        assertThat(badMcc.statusCode()).isEqualTo(400);
        assertThat(blankName.statusCode()).isEqualTo(400);
        assertThat(badCode.statusCode()).isEqualTo(400);
        assertThat(api.get("/admin/v1/merchants/" + code)
                        .bearer(OPERATOR_KEY)
                        .send()
                        .statusCode())
                .isEqualTo(404);
    }

    @Test
    void aKeyIsShownOnceStoredAsAHashAndIdentifiesItsMerchant() {
        putMerchant(code, "Coffee Corner");
        HttpResponse<String> created = putKey(code, "till");
        HttpResponse<String> again = putKey(code, "till");

        assertThat(created.statusCode()).isEqualTo(201);
        assertThat(created.headers().firstValue("Cache-Control")).hasValue("no-store");
        String key = ApiClient.json(created).get("key").asString();
        assertThat(key).startsWith("sk_").hasSizeGreaterThan(40);
        assertThat(ApiClient.json(created).get("prefix").asString()).isEqualTo(key.substring(0, 10));
        assertThat(again.statusCode()).isEqualTo(200);
        assertThat(ApiClient.json(again).has("key")).isFalse();

        // Only the hash is stored.
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM api_keys WHERE key_sha256 = ?", Long.class, ApiKeys.sha256(key)))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM api_keys WHERE key_sha256 = ? OR key_prefix = ?", Long.class, key, key))
                .isZero();

        JsonNode me = ApiClient.json(merchant(key));
        assertThat(me.get("code").asString()).isEqualTo(code);
        assertThat(me.get("mcc").asString()).isEqualTo("5814");
        // The merchant's details list the key without it.
        JsonNode details = ApiClient.json(
                api.get("/admin/v1/merchants/" + code).bearer(OPERATOR_KEY).send());
        assertThat(details.get("apiKeys").get(0).get("name").asString()).isEqualTo("till");
        assertThat(details.get("apiKeys").get(0).has("key")).isFalse();
        assertThat(details.get("apiKeys").get(0).has("lastUsedAt")).isTrue();
    }

    @Test
    void revokedKeysAndSuspendedMerchantsAreRefused() {
        putMerchant(code, "Coffee Corner");
        String till = ApiClient.json(putKey(code, "till")).get("key").asString();
        String web = ApiClient.json(putKey(code, "web")).get("key").asString();

        assertThat(api.delete("/admin/v1/merchants/" + code + "/api-keys/till")
                        .bearer(OPERATOR_KEY)
                        .send()
                        .statusCode())
                .isEqualTo(204);
        assertThat(merchant(till).statusCode()).isEqualTo(401);
        assertThat(merchant(web).statusCode()).isEqualTo(200);

        // The name can be used again, for a new key.
        String newTill = ApiClient.json(putKey(code, "till")).get("key").asString();
        assertThat(newTill).isNotEqualTo(till);
        assertThat(merchant(newTill).statusCode()).isEqualTo(200);

        api.patch("/admin/v1/merchants/" + code)
                .bearer(OPERATOR_KEY)
                .body("{\"status\": \"SUSPENDED\"}")
                .send();
        assertThat(merchant(web).statusCode()).isEqualTo(401);
        api.patch("/admin/v1/merchants/" + code)
                .bearer(OPERATOR_KEY)
                .body("{\"status\": \"ACTIVE\"}")
                .send();
        assertThat(merchant(web).statusCode()).isEqualTo(200);
    }

    @Test
    void atMostFiveActiveKeysEvenUnderConcurrency() throws Exception {
        putMerchant(code, "Coffee Corner");
        List<CompletableFuture<Integer>> futures = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            String name = "k" + i;
            futures.add(CompletableFuture.supplyAsync(() -> putKey(code, name).statusCode()));
        }
        int created = 0;
        for (CompletableFuture<Integer> future : futures) {
            int status = future.get();
            assertThat(status).isIn(201, 409);
            created += status == 201 ? 1 : 0;
        }
        assertThat(created).isEqualTo(5);
        HttpResponse<String> sixth = putKey(code, "extra");
        assertThat(ApiClient.json(sixth).get("code").asString()).isEqualTo("TOO_MANY_KEYS");
    }

    @Test
    void eachKindOfKeyOpensOnlyItsOwnApi() {
        putMerchant(code, "Coffee Corner");
        String key = ApiClient.json(putKey(code, "till")).get("key").asString();

        assertThat(api.get("/admin/v1/merchants").bearer(key).send().statusCode())
                .isEqualTo(401);
        assertThat(merchant(OPERATOR_KEY).statusCode()).isEqualTo(401);
        assertThat(api.get("/v1/merchant").send().statusCode()).isEqualTo(401);
        assertThat(api.get("/admin/v1/merchants").send().statusCode()).isEqualTo(401);
        assertThat(api.get("/actuator/health").withoutContractCheck().send().statusCode())
                .isEqualTo(200);
    }

    // --- Helpers.

    private HttpResponse<String> putMerchant(String code, String name) {
        return api.put("/admin/v1/merchants/" + code)
                .bearer(OPERATOR_KEY)
                .body("""
                        {"name": "%s", "mcc": "5814", "city": "Lisboa", "country": "PT"}
                        """.formatted(name))
                .send();
    }

    private HttpResponse<String> putKey(String code, String name) {
        return api.put("/admin/v1/merchants/" + code + "/api-keys/" + name)
                .bearer(OPERATOR_KEY)
                .send();
    }

    private HttpResponse<String> merchant(String key) {
        return api.get("/v1/merchant").bearer(key).send();
    }
}
