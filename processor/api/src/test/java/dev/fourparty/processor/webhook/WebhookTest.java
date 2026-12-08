package dev.fourparty.processor.webhook;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import dev.fourparty.processor.ApiClient;
import dev.fourparty.processor.IntegrationTest;
import dev.fourparty.processor.payment.FakeNetwork;
import dev.fourparty.processor.web.PublicId;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Webhook endpoints, signed delivery, retries and the event log (ADR 0034), against a receiver over
 * real HTTP. Responses are checked against payments.yaml; a delivered body is checked through the
 * event log, which serves the same bytes. The scheduled worker is off in tests: each test runs it.
 */
@IntegrationTest
class WebhookTest {

    static final String OPERATOR_KEY = "dev-operator-key-change-me";
    static final String CARD = "4895370000000015";
    static final FakeNetwork NETWORK = new FakeNetwork();
    static final JsonMapper JSON = JsonMapper.builder().build();

    /** What the receiver got: path, headers and the exact body. */
    record Delivery(String path, Map<String, List<String>> headers, String body) {
        String header(String name) {
            return headers.entrySet().stream()
                    .filter(e -> e.getKey().equalsIgnoreCase(name))
                    .findFirst()
                    .map(e -> e.getValue().getFirst())
                    .orElse(null);
        }
    }

    static HttpServer receiver;
    static final List<Delivery> DELIVERIES = new CopyOnWriteArrayList<>();
    /** The status the receiver answers with. */
    static final AtomicInteger ANSWER = new AtomicInteger(200);

    @DynamicPropertySource
    static void network(DynamicPropertyRegistry registry) {
        registry.add("processor.network.url", NETWORK::url);
        registry.add("processor.network.key", () -> "test-acquirer-key");
    }

    @BeforeAll
    static void startReceiver() throws IOException {
        receiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        receiver.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            DELIVERIES.add(
                    new Delivery(exchange.getRequestURI().getPath(), Map.copyOf(exchange.getRequestHeaders()), body));
            exchange.sendResponseHeaders(ANSWER.get(), -1);
            exchange.close();
        });
        receiver.start();
    }

    @AfterAll
    static void stop() {
        receiver.stop(0);
        NETWORK.close();
    }

    @LocalServerPort
    int port;

    @Autowired
    WebhookDeliveryWorker worker;

    @Autowired
    JdbcTemplate jdbc;

    ApiClient api;
    String key;
    String path;

    @BeforeEach
    void setUp() {
        NETWORK.reset();
        ANSWER.set(200);
        api = new ApiClient(port);
        String code = "shop-" + ThreadLocalRandom.current().nextInt(1_000_000_000);
        api.put("/admin/v1/merchants/" + code).bearer(OPERATOR_KEY).body("""
                        {"name": "Coffee Corner", "mcc": "5814", "city": "Lisboa", "country": "PT"}
                        """).send();
        key = ApiClient.json(api.put("/admin/v1/merchants/" + code + "/api-keys/till")
                        .bearer(OPERATOR_KEY)
                        .send())
                .get("key")
                .asString();
        path = "/hooks/" + code;
    }

    @AfterEach
    void contractsHeld() {
        assertThat(NETWORK.specViolations).isEmpty();
    }

    @Test
    void endpointsAreCreatedListedAndDeleted() {
        String idempotencyKey = UUID.randomUUID().toString();
        HttpResponse<String> created = createEndpoint(url(), idempotencyKey);

        assertThat(created.statusCode()).isEqualTo(201);
        JsonNode endpoint = ApiClient.json(created);
        assertThat(endpoint.get("secret").asString()).startsWith("whsec_");
        assertThat(endpoint.get("status").asString()).isEqualTo("ENABLED");

        HttpResponse<String> replay = createEndpoint(url(), idempotencyKey);
        assertThat(replay.headers().firstValue("Idempotent-Replayed")).hasValue("true");
        assertThat(ApiClient.json(replay).get("id").asString())
                .isEqualTo(endpoint.get("id").asString());
        assertThat(problem(createEndpoint(url() + "/other", idempotencyKey))).isEqualTo("422 IDEMPOTENCY_KEY_REUSED");
        assertThat(problem(createEndpoint(
                        "ftp://example.com/hook", UUID.randomUUID().toString())))
                .isEqualTo("400 VALIDATION_FAILED");
        assertThat(problem(createEndpoint("/relative", UUID.randomUUID().toString())))
                .isEqualTo("400 VALIDATION_FAILED");

        JsonNode list = endpoints();
        assertThat(list).hasSize(1);
        assertThat(list.get(0).has("secret")).isFalse();

        for (int i = 0; i < 4; i++) {
            assertThat(createEndpoint(url() + "/" + i, UUID.randomUUID().toString())
                            .statusCode())
                    .isEqualTo(201);
        }
        assertThat(problem(createEndpoint(url() + "/6", UUID.randomUUID().toString())))
                .isEqualTo("409 TOO_MANY_WEBHOOK_ENDPOINTS");

        String id = endpoint.get("id").asString();
        assertThat(api.delete("/v1/webhook-endpoints/" + id).bearer(key).send().statusCode())
                .isEqualTo(204);
        // Deleting again succeeds again (no Idempotency-Key needed); an unknown id doesn't.
        assertThat(api.delete("/v1/webhook-endpoints/" + id).bearer(key).send().statusCode())
                .isEqualTo(204);
        assertThat(problem(api.delete("/v1/webhook-endpoints/"
                                + PublicId.encode(PublicId.WEBHOOK_ENDPOINT, UUID.randomUUID()))
                        .bearer(key)
                        .send()))
                .isEqualTo("404 NOT_FOUND");
        assertThat(endpoints()).hasSize(4);
        assertThat(createEndpoint(url() + "/again", UUID.randomUUID().toString())
                        .statusCode())
                .isEqualTo(201);
    }

    @Test
    void eventsAreSignedAndDeliveredAsTheEventLogShowsThem() throws Exception {
        String secret = ApiClient.json(createEndpoint(url(), UUID.randomUUID().toString()))
                .get("secret")
                .asString();
        String payment = authorize(1_500);
        assertThat(api.post("/v1/payments/" + payment + "/capture")
                        .bearer(key)
                        .idempotencyKey(UUID.randomUUID().toString())
                        .send()
                        .statusCode())
                .isEqualTo(200);

        deliverAll();

        List<Delivery> mine = mine();
        assertThat(mine)
                .extracting(d -> d.header("Mooring-Event-Type"))
                .containsExactlyInAnyOrder("payment.authorized", "payment.captured");
        for (Delivery d : mine) {
            JsonNode event = JSON.readTree(d.body());
            assertThat(d.header("Mooring-Event-Id")).isEqualTo(event.get("id").asString());
            assertThat(d.header("Content-Type")).startsWith("application/json");
            assertThat(event.get("data").get("object").get("id").asString()).isEqualTo(payment);
            // Checked the way a merchant would: HMAC-SHA256 of "t.body" with the endpoint's secret.
            String signature = d.header("Mooring-Signature");
            assertThat(signature).matches("^t=[0-9]+,v1=[0-9a-f]{64}$");
            String t = signature.substring(2, signature.indexOf(','));
            assertThat(signature.substring(signature.indexOf("v1=") + 3)).isEqualTo(hmac(secret, t + "." + d.body()));
            assertThat(Math.abs(System.currentTimeMillis() / 1000 - Long.parseLong(t)))
                    .isLessThan(60);
            // The event log serves the very same bytes.
            assertThat(api.get("/v1/events/" + event.get("id").asString())
                            .bearer(key)
                            .send()
                            .body())
                    .isEqualTo(d.body());
        }
        Delivery captured = mine.stream()
                .filter(d -> d.header("Mooring-Event-Type").equals("payment.captured"))
                .findFirst()
                .orElseThrow();
        assertThat(JSON.readTree(captured.body())
                        .get("data")
                        .get("object")
                        .get("status")
                        .asString())
                .isEqualTo("CAPTURED");

        JsonNode page = ApiClient.json(api.get("/v1/events?limit=1").bearer(key).send());
        assertThat(page.get("data")).hasSize(1);
        assertThat(page.get("data").get(0).get("type").asString()).isEqualTo("payment.captured");
        JsonNode older = ApiClient.json(
                api.get("/v1/events?limit=1&cursor=" + page.get("nextCursor").asString())
                        .bearer(key)
                        .send());
        assertThat(older.get("data").get(0).get("type").asString()).isEqualTo("payment.authorized");
        assertThat(older.has("nextCursor")).isFalse();

        assertThat(problem(api.get("/v1/events?limit=0").bearer(key).send())).isEqualTo("400 VALIDATION_FAILED");
    }

    @Test
    void aFailingEndpointIsRetriedThenGivenUp() {
        createEndpoint(url(), UUID.randomUUID().toString());
        ANSWER.set(500);
        authorize(800);

        // Backoff is zero in tests: every run is the next attempt.
        for (int i = 0; i < 15; i++) {
            worker.runOnce();
        }

        assertThat(mine()).hasSize(12);
        assertThat(mine())
                .extracting(d -> d.header("Mooring-Event-Id"))
                .containsOnly(mine().getFirst().header("Mooring-Event-Id"));
        Map<String, Object> delivery = jdbc.queryForMap("""
                SELECT d.status, d.attempts, d.last_status FROM webhook_deliveries d
                JOIN webhook_endpoints w ON w.id = d.endpoint_id WHERE w.url = ?
                """, url());
        assertThat(delivery.get("status")).isEqualTo("FAILED");
        assertThat(delivery.get("attempts")).isEqualTo(12);
        assertThat(delivery.get("last_status")).isEqualTo(500);

        // Later events still go, once the receiver is back.
        ANSWER.set(204);
        authorize(900);
        deliverAll();
        assertThat(mine()).hasSize(13);
    }

    @Test
    void aDeletedEndpointGetsNothingMore() {
        String id = ApiClient.json(createEndpoint(url(), UUID.randomUUID().toString()))
                .get("id")
                .asString();
        authorize(600);
        api.delete("/v1/webhook-endpoints/" + id).bearer(key).send();

        deliverAll();

        assertThat(mine()).isEmpty();
        // The event itself is still in the log.
        assertThat(ApiClient.json(api.get("/v1/events").bearer(key).send()).get("data"))
                .hasSize(1);
    }

    @Test
    void anotherMerchantsEventIsNotFound() {
        assertThat(problem(api.get("/v1/events/" + PublicId.encode(PublicId.EVENT, UUID.randomUUID()))
                        .bearer(key)
                        .send()))
                .isEqualTo("404 NOT_FOUND");
    }

    // --- Helpers.

    private String url() {
        return "http://127.0.0.1:" + receiver.getAddress().getPort() + path;
    }

    private List<Delivery> mine() {
        return DELIVERIES.stream().filter(d -> d.path().startsWith(path)).toList();
    }

    private void deliverAll() {
        for (int i = 0; i < 5 && worker.runOnce() > 0; i++) {
            // until nothing is left
        }
    }

    private HttpResponse<String> createEndpoint(String url, String idempotencyKey) {
        return api.post("/v1/webhook-endpoints")
                .bearer(key)
                .idempotencyKey(idempotencyKey)
                .body("{\"url\": \"%s\"}".formatted(url))
                .send();
    }

    private JsonNode endpoints() {
        return ApiClient.json(api.get("/v1/webhook-endpoints").bearer(key).send())
                .get("data");
    }

    private String authorize(long amountMinor) {
        JsonNode payment = ApiClient.json(api.post("/v1/payments")
                .bearer(key)
                .idempotencyKey(UUID.randomUUID().toString())
                .body("""
                        {"amount": {"amountMinor": %d, "currency": "EUR"},
                         "card": {"number": "%s", "expMonth": 12, "expYear": 2029},
                         "entryMode": "CONTACTLESS"}
                        """.formatted(amountMinor, CARD))
                .send());
        assertThat(payment.get("status").asString()).isEqualTo("AUTHORIZED");
        return payment.get("id").asString();
    }

    private static String problem(HttpResponse<String> response) {
        return response.statusCode() + " "
                + ApiClient.json(response).get("code").asString();
    }

    private static String hmac(String secret, String message) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(message.getBytes(StandardCharsets.UTF_8)));
    }
}
