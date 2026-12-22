package dev.fourparty.network.clearing;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.network.ApiClient;
import dev.fourparty.network.IntegrationTest;
import dev.fourparty.network.routing.FakeIssuer;
import dev.fourparty.network.routing.ReversalOutboxWorker;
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
 * Clearing (C3 design; ADR 0028) end to end: authorizations routed to a real HTTP {@link FakeIssuer},
 * then cleared through the acquirer interface and delivered by the outbox worker. Responses are
 * checked against contracts/network/v1/acquirer.yaml.
 */
@IntegrationTest
class ClearingTest {

    static final String OPERATOR_KEY = "dev-operator-key-change-me";

    @LocalServerPort
    int port;

    @Autowired
    ClearingOutboxWorker outbox;

    @Autowired
    ReversalOutboxWorker reversals;

    @Autowired
    JdbcTemplate jdbc;

    ApiClient api;
    FakeIssuer issuer;
    String bin;
    String acquirerKey;

    @BeforeEach
    void setUp() throws Exception {
        api = new ApiClient(port);
        issuer = new FakeIssuer();
        int n = ThreadLocalRandom.current().nextInt(1_000_000);
        bin = registerIssuer("iss-c" + n, issuer, n);
        acquirerKey = ApiClient.json(operator("/v1/members/acq-c" + n, """
                        {"name": "Acquirer", "role": "ACQUIRER"}
                        """))
                .get("issuedKey")
                .asString();
    }

    @AfterEach
    void tearDown() {
        issuer.close();
        // Leave no due batch behind for another test's runOnce() (they share the database).
        jdbc.update(
                "UPDATE issuer_clearing_batches SET status = 'DELIVERED', delivered_at = now() WHERE status = 'PENDING'");
    }

    @Test
    void acceptsAnApprovedAuthorizationAndDeliversItToTheIssuer() {
        String auth = authorize(bin + "00001234", 1200);

        JsonNode result = clear("b-" + UUID.randomUUID(), record("r-1", auth, 1000, "EUR"));

        JsonNode line = result.get("records").get(0);
        assertThat(line.get("status").asString()).isEqualTo("ACCEPTED");
        assertThat(line.get("clearingId").asString()).startsWith("clr_");
        assertThat(line.has("reason")).isFalse();

        assertThat(outbox.runOnce()).isEqualTo(1);
        FakeIssuer.Received delivered = issuer.clearingBatches().getFirst();
        ApiClient.ISSUER.assertRequestMatches(delivered.path(), delivered.raw());
        assertThat(delivered.body().get("batchId").asString()).startsWith("nwc-");
        JsonNode sent = delivered.body().get("records").get(0);
        assertThat(sent.get("clearingId").asString())
                .isEqualTo(line.get("clearingId").asString());
        assertThat(sent.get("originalMessageId").asString())
                .isEqualTo(issuer.authorizations()
                        .getFirst()
                        .body()
                        .get("messageId")
                        .asString());
        assertThat(sent.get("authorizationCode").asString()).isEqualTo("A1B2C3");
        assertThat(sent.get("amount").get("amountMinor").asLong()).isEqualTo(1000);
        assertThat(sent.get("acquirerId").asString()).startsWith("acq-c");
        assertThat(sent.get("merchant").get("name").asString()).isEqualTo("Coffee Corner");

        assertThat(outbox.runOnce()).isZero(); // delivered once, not again
    }

    @Test
    void rejectsWhatCannotBeCleared() {
        String approved = authorize(bin + "00001234", 500);
        String cleared = authorize(bin + "00001234", 500);
        clear("b-" + UUID.randomUUID(), record("first-" + UUID.randomUUID(), cleared, 500, "EUR"));
        String reversed = authorize(bin + "00001234", 500);
        reverse(reversed);
        issuer.mode = FakeIssuer.Mode.DECLINE_51;
        String declined = authorize(bin + "00001234", 500);
        issuer.mode = FakeIssuer.Mode.APPROVE;

        JsonNode result = clear(
                "b-" + UUID.randomUUID(),
                record("r-unknown", "no-such-message", 100, "EUR"),
                record("r-declined", declined, 100, "EUR"),
                record("r-reversed", reversed, 100, "EUR"),
                record("r-cleared", cleared, 100, "EUR"),
                record("r-currency", approved, 100, "USD"),
                record("r-too-much", approved, 501, "EUR"),
                record("r-ok", approved, 500, "EUR"),
                record("r-ok", approved, 500, "EUR"));

        assertThat(reasons(result))
                .containsExactly(
                        "UNKNOWN_AUTHORIZATION",
                        "NOT_APPROVED",
                        "REVERSED",
                        "ALREADY_CLEARED",
                        "CURRENCY_MISMATCH",
                        "AMOUNT_EXCEEDS_AUTHORIZATION",
                        "ACCEPTED",
                        "DUPLICATE_RECORD");
    }

    @Test
    void aResentBatchGetsTheSameAnswerAndClearsOnce() {
        String auth = authorize(bin + "00001234", 700);
        String batchId = "b-" + UUID.randomUUID();
        String body = batch(batchId, record("r-" + UUID.randomUUID(), auth, 700, "EUR"));

        JsonNode first = ApiClient.json(post(body));
        HttpResponse<String> again = post(body);

        assertThat(again.statusCode()).isEqualTo(200);
        assertThat(ApiClient.json(again)).isEqualTo(first);
        assertThat(count(
                        "SELECT count(*) FROM clearing_records c JOIN clearing_batches b ON b.id = c.clearing_batch_id"
                                + " WHERE b.acquirer_batch_id = ?",
                        batchId))
                .isEqualTo(1);

        HttpResponse<String> changed = post(batch(batchId, record("r-other", auth, 600, "EUR")));
        assertThat(changed.statusCode()).isEqualTo(422);
        assertThat(ApiClient.json(changed).get("code").asString()).isEqualTo("BATCH_ID_REUSED");
    }

    @Test
    void aRecordAcceptedOnceIsADuplicateUnderANewBatchId() {
        String auth = authorize(bin + "00001234", 700);
        String recordId = "r-" + UUID.randomUUID();
        clear("b-" + UUID.randomUUID(), record(recordId, auth, 700, "EUR"));

        JsonNode again = clear("b-" + UUID.randomUUID(), record(recordId, auth, 700, "EUR"));

        assertThat(reasons(again)).containsExactly("DUPLICATE_RECORD");
        assertThat(again.get("records").get(0).get("clearingId").asString()).startsWith("clr_");
    }

    @Test
    void aReversalAfterClearingIsNotForwarded() {
        String auth = authorize(bin + "00001234", 900);
        clear("b-" + UUID.randomUUID(), record("r-" + UUID.randomUUID(), auth, 900, "EUR"));

        JsonNode answer = reverse(auth);
        reversals.runOnce();

        assertThat(answer.get("responseCode").asString()).isEqualTo("00");
        assertThat(issuer.reversals()).isEmpty();
    }

    @Test
    void deliveryRetriesUntilTheIssuerAppliesTheBatch() {
        String auth = authorize(bin + "00001234", 300);
        clear("b-" + UUID.randomUUID(), record("r-" + UUID.randomUUID(), auth, 300, "EUR"));
        issuer.mode = FakeIssuer.Mode.ERROR;

        assertThat(outbox.runOnce()).isZero();
        issuer.mode = FakeIssuer.Mode.APPROVE;
        jdbc.update(
                "UPDATE issuer_clearing_batches SET next_attempt_at = now() - interval '1 second' WHERE status = 'PENDING'");
        assertThat(outbox.runOnce()).isEqualTo(1);

        assertThat(issuer.clearingBatches()).hasSize(2);
        assertThat(issuer.clearingBatches().get(1).body().get("batchId"))
                .isEqualTo(issuer.clearingBatches().get(0).body().get("batchId"));
    }

    @Test
    void aBatchIsSplitPerIssuer() throws Exception {
        try (FakeIssuer other = new FakeIssuer()) {
            int n = ThreadLocalRandom.current().nextInt(1_000_000);
            String otherBin = registerIssuer("iss-o" + n, other, n);
            String mine = authorize(bin + "00001234", 400);
            String theirs = authorize(otherBin + "00001234", 400);

            clear(
                    "b-" + UUID.randomUUID(),
                    record("r-" + UUID.randomUUID(), mine, 400, "EUR"),
                    record("r-" + UUID.randomUUID(), theirs, 400, "EUR"));

            assertThat(outbox.runOnce()).isEqualTo(2);
            assertThat(issuer.clearingBatches().getFirst().body().get("records"))
                    .hasSize(1);
            assertThat(other.clearingBatches().getFirst().body().get("records")).hasSize(1);
        }
    }

    @Test
    void twoBatchesRacingForOneAuthorizationClearItOnce() throws Exception {
        String auth = authorize(bin + "00001234", 800);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(4);
        try {
            java.util.List<java.util.concurrent.Future<JsonNode>> answers = new java.util.ArrayList<>();
            for (int i = 0; i < 4; i++) {
                String body = batch("b-" + UUID.randomUUID(), record("r-" + UUID.randomUUID(), auth, 800, "EUR"));
                answers.add(pool.submit(() -> ApiClient.json(post(body))));
            }
            java.util.List<String> outcomes = new java.util.ArrayList<>();
            for (var answer : answers) {
                outcomes.addAll(reasons(answer.get()));
            }
            assertThat(outcomes)
                    .containsExactlyInAnyOrder("ACCEPTED", "ALREADY_CLEARED", "ALREADY_CLEARED", "ALREADY_CLEARED");
        } finally {
            pool.shutdown();
        }
    }

    @Test
    void clearingRacingAReversalEndsOneWayOrTheOther() throws Exception {
        for (int i = 0; i < 5; i++) {
            issuer.received.clear();
            String auth = authorize(bin + "00001234", 600);
            var cleared = java.util.concurrent.CompletableFuture.supplyAsync(
                    () -> clear("b-" + UUID.randomUUID(), record("r-" + UUID.randomUUID(), auth, 600, "EUR")));
            var reversed = java.util.concurrent.CompletableFuture.supplyAsync(() -> reverse(auth));
            String outcome = reasons(cleared.get()).getFirst();
            reversed.get();
            reversals.runOnce();

            // Either the clearing won (the reversal changes nothing) or the reversal did (it is forwarded).
            if (outcome.equals("ACCEPTED")) {
                assertThat(issuer.reversals()).isEmpty();
            } else {
                assertThat(outcome).isEqualTo("REVERSED");
                assertThat(issuer.reversals()).hasSize(1);
            }
        }
    }

    @Test
    void anUnknownAcquirerKeyIsUnauthorized() {
        HttpResponse<String> response = api.post("/acquirer/v1/clearing-batches")
                .against(ApiClient.ACQUIRER)
                .bearer("not-a-key")
                .body(batch("b-1", record("r-1", "m-1", 100, "EUR")))
                .send();

        assertThat(response.statusCode()).isEqualTo(401);
    }

    // --- Helpers.

    private String registerIssuer(String code, FakeIssuer fake, int n) {
        String prefix = "6" + String.format("%07d", n);
        operator("/v1/members/" + code, """
                {"name": "Issuer", "role": "ISSUER", "endpoint": "%s", "outboundKey": "issuer-outbound-key-0123"}
                """.formatted(fake.endpoint()));
        operator("/v1/members/" + code + "/bins/" + prefix, null);
        return prefix;
    }

    @Test
    void refundsGiveBackPartOfAClearedSaleAndReachTheIssuer() {
        String auth = authorize(bin + "00001234", 1000);
        clear("b-" + UUID.randomUUID(), record("sale-" + UUID.randomUUID(), auth, 900, "EUR"));
        reverse(auth); // after clearing a reversal changes nothing, and doesn't block a refund
        outbox.runOnce();

        JsonNode result = clear(
                "b-" + UUID.randomUUID(),
                refund("ref-1-" + UUID.randomUUID(), auth, 300),
                refund("ref-2-" + UUID.randomUUID(), auth, 600),
                refund("ref-3-" + UUID.randomUUID(), auth, 1));

        assertThat(reasons(result)).containsExactly("ACCEPTED", "ACCEPTED", "REFUND_EXCEEDS_CLEARED");
        assertThat(outbox.runOnce()).isEqualTo(1);
        FakeIssuer.Received delivered = issuer.clearingBatches().getLast();
        ApiClient.ISSUER.assertRequestMatches(delivered.path(), delivered.raw());
        JsonNode first = delivered.body().get("records").get(0);
        assertThat(first.get("type").asString()).isEqualTo("REFUND");
        assertThat(first.get("amount").get("amountMinor").asLong()).isEqualTo(300);
        assertThat(first.get("originalMessageId").asString())
                .isEqualTo(issuer.authorizations()
                        .getLast()
                        .body()
                        .get("messageId")
                        .asString());
    }

    @Test
    void refusesARefundWithoutASaleOrInAnotherCurrency() {
        String approved = authorize(bin + "00001234", 500);
        String cleared = authorize(bin + "00001234", 500);
        clear("b-" + UUID.randomUUID(), record("s-" + UUID.randomUUID(), cleared, 400, "EUR"));

        JsonNode result = clear(
                "b-" + UUID.randomUUID(),
                refund("x-unknown-" + UUID.randomUUID(), "no-such-message", 100),
                refund("x-uncleared-" + UUID.randomUUID(), approved, 100),
                record("x-currency-" + UUID.randomUUID(), cleared, 100, "USD")
                        .replace("}}", "}, \"type\": \"REFUND\"}"),
                refund("x-too-much-" + UUID.randomUUID(), cleared, 401),
                refund("x-all-" + UUID.randomUUID(), cleared, 400));

        assertThat(reasons(result))
                .containsExactly(
                        "UNKNOWN_AUTHORIZATION",
                        "NOT_CLEARED",
                        "CURRENCY_MISMATCH",
                        "REFUND_EXCEEDS_CLEARED",
                        "ACCEPTED");
        // A refund is not a sale: the authorization can't be cleared again by a refund-free record either.
        assertThat(reasons(clear("b-" + UUID.randomUUID(), record("s2-" + UUID.randomUUID(), cleared, 100, "EUR"))))
                .containsExactly("ALREADY_CLEARED");
    }

    @Test
    void aResentRefundBatchGetsItsStoredAnswerAndTheTypeIsPartOfTheBatch() {
        String auth = authorize(bin + "00001234", 500);
        clear("b-" + UUID.randomUUID(), record("s-" + UUID.randomUUID(), auth, 500, "EUR"));
        String batchId = "b-" + UUID.randomUUID();
        String recordId = "ref-" + UUID.randomUUID();

        JsonNode first = clear(batchId, refund(recordId, auth, 200));
        JsonNode again = clear(batchId, refund(recordId, auth, 200));
        HttpResponse<String> asSale = post(batch(batchId, record(recordId, auth, 200, "EUR")));

        assertThat(again).isEqualTo(first);
        assertThat(asSale.statusCode()).isEqualTo(422);
        assertThat(count("SELECT count(*) FROM clearing_records WHERE acquirer_record_id = ?", recordId))
                .isEqualTo(1);
    }

    private HttpResponse<String> operator(String path, String body) {
        ApiClient.Call call = api.put(path).bearer(OPERATOR_KEY);
        return body == null ? call.send() : call.body(body).send();
    }

    /** Authorizes an amount and returns the acquirer's message id. */
    private String authorize(String pan, long amountMinor) {
        String id = "m-" + UUID.randomUUID();
        HttpResponse<String> response = api.post("/acquirer/v1/authorizations")
                .against(ApiClient.ACQUIRER)
                .bearer(acquirerKey)
                .body("""
                        {"messageId": "%s", "stan": "000001", "rrn": "000000000001", "pan": "%s",
                         "expMonth": 12, "expYear": 2029, "amount": {"amountMinor": %d, "currency": "EUR"},
                         "entryMode": "CONTACTLESS",
                         "merchant": {"name": "Coffee Corner", "mcc": "5814", "city": "Lisboa", "country": "PT"},
                         "transmittedAt": "2026-12-07T10:00:00Z"}
                        """.formatted(id, pan, amountMinor))
                .send();
        assertThat(response.statusCode()).isEqualTo(200);
        return id;
    }

    private JsonNode reverse(String originalId) {
        HttpResponse<String> response = api.post("/acquirer/v1/reversals")
                .against(ApiClient.ACQUIRER)
                .bearer(acquirerKey)
                .body("""
                        {"messageId": "r-%s", "originalMessageId": "%s", "reason": "CANCELLED",
                         "transmittedAt": "2026-12-07T10:00:05Z"}
                        """.formatted(UUID.randomUUID(), originalId))
                .send();
        assertThat(response.statusCode()).isEqualTo(200);
        return ApiClient.json(response);
    }

    private static String record(String recordId, String originalMessageId, long amountMinor, String currency) {
        return """
                {"recordId": "%s", "originalMessageId": "%s", "amount": {"amountMinor": %d, "currency": "%s"}}
                """.formatted(recordId, originalMessageId, amountMinor, currency);
    }

    private static String refund(String recordId, String originalMessageId, long amountMinor) {
        return """
                {"recordId": "%s", "originalMessageId": "%s", "amount": {"amountMinor": %d, "currency": "EUR"},
                 "type": "REFUND"}
                """.formatted(recordId, originalMessageId, amountMinor);
    }

    private static String batch(String batchId, String... records) {
        return "{\"batchId\": \"%s\", \"records\": [%s]}".formatted(batchId, String.join(",", records));
    }

    private HttpResponse<String> post(String body) {
        return api.post("/acquirer/v1/clearing-batches")
                .against(ApiClient.ACQUIRER)
                .bearer(acquirerKey)
                .body(body)
                .send();
    }

    private JsonNode clear(String batchId, String... records) {
        HttpResponse<String> response = post(batch(batchId, records));
        assertThat(response.statusCode()).isEqualTo(200);
        return ApiClient.json(response);
    }

    private static java.util.List<String> reasons(JsonNode result) {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (JsonNode line : result.get("records")) {
            out.add(
                    line.has("reason")
                            ? line.get("reason").asString()
                            : line.get("status").asString());
        }
        return out;
    }

    private long count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }
}
