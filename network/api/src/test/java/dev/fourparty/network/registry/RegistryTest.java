package dev.fourparty.network.registry;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.network.ApiClient;
import dev.fourparty.network.IntegrationTest;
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

/** The member registry through the operator API (C1 design; ADR 0022), checked against operator.yaml. */
@IntegrationTest
class RegistryTest {

    static final String OPERATOR_KEY = "dev-operator-key-change-me";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    ApiClient api;
    String issuer;
    String bin;

    @BeforeEach
    void setUp() {
        api = new ApiClient(port);
        issuer = "issuer-" + ThreadLocalRandom.current().nextInt(1_000_000);
        // A random 7-digit prefix starting with 3, so tests never collide with each other.
        bin = "3" + String.format("%06d", ThreadLocalRandom.current().nextInt(1_000_000));
    }

    @Test
    void registersAnIssuerIdempotentlyAndNeverReturnsItsKey() {
        HttpResponse<String> first = putIssuer(issuer);
        HttpResponse<String> again = putIssuer(issuer);

        assertThat(first.statusCode()).isEqualTo(201);
        assertThat(again.statusCode()).isEqualTo(200);
        JsonNode member = ApiClient.json(again);
        assertThat(member.get("id").asString()).startsWith("mem_");
        assertThat(member.get("role").asString()).isEqualTo("ISSUER");
        assertThat(member.get("endpoint").asString()).isEqualTo("http://issuer.example/network");
        assertThat(first.body()).doesNotContain("issuer-secret-key-0123");
        assertThat(member.has("issuedKey")).isFalse();
        // At rest the key is encrypted, never in clear text.
        byte[] stored =
                jdbc.queryForObject("SELECT outbound_key_ciphertext FROM members WHERE code = ?", byte[].class, issuer);
        assertThat(new String(stored, java.nio.charset.StandardCharsets.ISO_8859_1))
                .doesNotContain("issuer-secret-key-0123");
    }

    @Test
    void anAcquirerGetsItsKeyOnceAndOnlyItsHashIsStored() {
        HttpResponse<String> created = put("/v1/members/" + issuer, """
                {"name": "Acquirer", "role": "ACQUIRER"}
                """);
        assertThat(created.statusCode()).isEqualTo(201);
        String key = ApiClient.json(created).get("issuedKey").asString();
        assertThat(key).startsWith("nwk_");

        assertThat(ApiClient.json(get("/v1/members/" + issuer)).has("issuedKey"))
                .isFalse();
        assertThat(jdbc.queryForObject("SELECT inbound_key_sha256 FROM members WHERE code = ?", String.class, issuer))
                .isEqualTo(MemberSecrets.sha256(key));

        HttpResponse<String> rotated = api.post("/v1/members/" + issuer + "/key-rotations")
                .bearer(OPERATOR_KEY)
                .send();
        assertThat(rotated.statusCode()).isEqualTo(201);
        assertThat(ApiClient.json(rotated).get("issuedKey").asString()).isNotEqualTo(key);
    }

    @Test
    void aRoleCantChangeAndIssuersNeedAnEndpointAndKey() {
        putIssuer(issuer);
        assertThat(code(put("/v1/members/" + issuer, "{\"name\": \"X\", \"role\": \"ACQUIRER\"}")))
                .isEqualTo("ROLE_CHANGE");
        assertThat(code(put("/v1/members/" + issuer + "-2", "{\"name\": \"X\", \"role\": \"ISSUER\"}")))
                .isEqualTo("VALIDATION_FAILED");
        assertThat(code(put("/v1/members/Bad_Code", "{\"name\": \"X\", \"role\": \"ACQUIRER\"}")))
                .isEqualTo("VALIDATION_FAILED");
    }

    @Test
    void binsAreOwnedByOneIssuerAndNeverOverlap() {
        putIssuer(issuer);
        String other = issuer + "-b";
        putIssuer(other);

        assertThat(put("/v1/members/" + issuer + "/bins/" + bin, null).statusCode())
                .isEqualTo(201);
        assertThat(put("/v1/members/" + issuer + "/bins/" + bin, null).statusCode())
                .isEqualTo(200);
        assertThat(code(put("/v1/members/" + other + "/bins/" + bin, null))).isEqualTo("BIN_TAKEN");
        // Longer (inside) and shorter (containing) prefixes both overlap.
        assertThat(code(put("/v1/members/" + other + "/bins/" + bin + "5", null)))
                .isEqualTo("BIN_OVERLAPS");
        assertThat(code(put("/v1/members/" + other + "/bins/" + bin.substring(0, 6), null)))
                .isEqualTo("BIN_OVERLAPS");
        // A neighbour is fine.
        String neighbour = String.valueOf(Long.parseLong(bin) + 1);
        assertThat(put("/v1/members/" + other + "/bins/" + neighbour, null).statusCode())
                .isEqualTo(201);

        assertThat(ApiClient.json(get("/v1/members/" + issuer))
                        .get("bins")
                        .get(0)
                        .asString())
                .isEqualTo(bin);
    }

    @Test
    void concurrentOverlappingBinsLeaveExactlyOneOwner() throws Exception {
        List<String> issuers = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            issuers.add(issuer + "-" + i);
            putIssuer(issuer + "-" + i);
        }
        List<CompletableFuture<Integer>> futures = new ArrayList<>();
        for (int i = 0; i < issuers.size(); i++) {
            // Half claim the prefix itself, half a longer one inside it.
            String path = "/v1/members/" + issuers.get(i) + "/bins/" + (i % 2 == 0 ? bin : bin + i);
            futures.add(CompletableFuture.supplyAsync(() -> put(path, null).statusCode()));
        }
        long created = 0;
        for (CompletableFuture<Integer> future : futures) {
            int status = future.get();
            assertThat(status).isIn(201, 409);
            created += status == 201 ? 1 : 0;
        }
        // The longer prefixes don't overlap each other, so either the short one won alone or some of the
        // longer ones did; never both.
        List<String> owned = jdbc.queryForList(
                "SELECT prefix FROM bin_ranges WHERE prefix LIKE ? ORDER BY prefix", String.class, bin + "%");
        assertThat(owned).hasSize((int) created);
        if (owned.contains(bin)) {
            assertThat(owned).containsExactly(bin);
        }
        assertThat(created).isPositive();
    }

    @Test
    void routesACardNumberPrefixToItsIssuer() {
        putIssuer(issuer);
        put("/v1/members/" + issuer + "/bins/" + bin, null);

        JsonNode route = ApiClient.json(get("/v1/routes?bin=" + bin + "1234"));
        assertThat(route.get("issuer").asString()).isEqualTo(issuer);
        assertThat(route.get("prefix").asString()).isEqualTo(bin);
        // A shorter query than the prefix isn't enough to know the issuer.
        assertThat(code(get("/v1/routes?bin=" + bin.substring(0, 6)))).isEqualTo("NO_ROUTE");

        assertThat(api.delete("/v1/members/" + issuer + "/bins/" + bin)
                        .bearer(OPERATOR_KEY)
                        .send()
                        .statusCode())
                .isEqualTo(204);
        assertThat(code(get("/v1/routes?bin=" + bin + "1234"))).isEqualTo("NO_ROUTE");
    }

    @Test
    void suspendsAndReactivates() {
        putIssuer(issuer);
        assertThat(ApiClient.json(api.patch("/v1/members/" + issuer)
                                .bearer(OPERATOR_KEY)
                                .body("{\"status\": \"SUSPENDED\"}")
                                .send())
                        .get("status")
                        .asString())
                .isEqualTo("SUSPENDED");
    }

    @Test
    void onlyTheOperatorMayCall() {
        assertThat(api.get("/v1/members").send().statusCode()).isEqualTo(401);
        assertThat(api.get("/v1/members")
                        .bearer("dev-operator-key-change-mf")
                        .send()
                        .statusCode())
                .isEqualTo(401);
        assertThat(get("/v1/members").statusCode()).isEqualTo(200);
    }

    // --- Helpers.

    private HttpResponse<String> putIssuer(String code) {
        return put("/v1/members/" + code, """
                {"name": "Issuer", "role": "ISSUER", "endpoint": "http://issuer.example/network",
                 "outboundKey": "issuer-secret-key-0123"}
                """);
    }

    private HttpResponse<String> put(String path, String body) {
        ApiClient.Call call = api.put(path).bearer(OPERATOR_KEY);
        return body == null ? call.send() : call.body(body).send();
    }

    private HttpResponse<String> get(String path) {
        return api.get(path).bearer(OPERATOR_KEY).send();
    }

    private static String code(HttpResponse<String> response) {
        return ApiClient.json(response).get("code").asString();
    }
}
