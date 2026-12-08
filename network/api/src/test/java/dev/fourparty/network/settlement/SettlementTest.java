package dev.fourparty.network.settlement;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.network.ApiClient;
import dev.fourparty.network.IntegrationTest;
import dev.fourparty.network.clearing.ClearingOutboxWorker;
import dev.fourparty.network.routing.FakeIssuer;
import java.net.http.HttpResponse;
import java.util.HashMap;
import java.util.Map;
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
 * Settlement (C4 design; ADR 0029) end to end: authorize and clear through the acquirer interface, close
 * a cycle through the operator API, then read the acquirer's report and receive the issuer's on a real
 * HTTP {@link FakeIssuer}. Responses are checked against the operator and acquirer specs, and the pushed
 * report against issuer.yaml.
 *
 * <p>Cycles take every unsettled record in the shared database, so each test first closes one to sweep
 * up what other tests left, and looks only at its own members' positions.
 */
@IntegrationTest
class SettlementTest {

    static final String OPERATOR_KEY = "dev-operator-key-change-me";

    @LocalServerPort
    int port;

    @Autowired
    ClearingOutboxWorker clearingOutbox;

    @Autowired
    SettlementOutboxWorker settlementOutbox;

    @Autowired
    JdbcTemplate jdbc;

    ApiClient api;
    FakeIssuer issuer;
    String issuerCode;
    String acquirerCode;
    String bin;
    String acquirerKey;

    @BeforeEach
    void setUp() throws Exception {
        api = new ApiClient(port);
        close(UUID.randomUUID().toString()); // sweep up other tests' records
        quietOutboxes();
        issuer = new FakeIssuer();
        int n = ThreadLocalRandom.current().nextInt(1_000_000);
        issuerCode = "iss-s" + n;
        acquirerCode = "acq-s" + n;
        bin = "7" + String.format("%07d", n);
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
        quietOutboxes();
    }

    private void quietOutboxes() {
        jdbc.update(
                "UPDATE issuer_clearing_batches SET status = 'DELIVERED', delivered_at = now() WHERE status = 'PENDING'");
        jdbc.update(
                "UPDATE issuer_settlement_outbox SET status = 'DELIVERED', delivered_at = now() WHERE status = 'PENDING'");
    }

    @Test
    void closingACycleFixesFeesPerRecordAndNetsPerMember() {
        clear(authorize(10_000), 10_000);
        clear(authorize(7_000), 6_250); // a partial capture; fees round half up: 12.5 → 13, 1.25 → 1, 0.625 → 1

        JsonNode cycle = ApiClient.json(close(UUID.randomUUID().toString()));

        assertThat(cycle.get("rates").get("interchangeBps").asInt()).isEqualTo(20);
        JsonNode issuerPosition = position(cycle, issuerCode);
        assertThat(issuerPosition.get("role").asString()).isEqualTo("ISSUER");
        assertThat(issuerPosition.get("recordCount").asInt()).isEqualTo(2);
        assertThat(minor(issuerPosition, "gross")).isEqualTo(16_250);
        assertThat(minor(issuerPosition, "interchange")).isEqualTo(20 + 13);
        assertThat(minor(issuerPosition, "schemeFees")).isEqualTo(1 + 1);
        assertThat(minor(issuerPosition, "net")).isEqualTo(16_250 - 33 + 2);
        assertThat(issuerPosition.get("direction").asString()).isEqualTo("PAY");
        JsonNode acquirerPosition = position(cycle, acquirerCode);
        assertThat(minor(acquirerPosition, "schemeFees")).isEqualTo(2 + 1);
        assertThat(minor(acquirerPosition, "net")).isEqualTo(16_250 - 33 - 3);

        // Money is conserved: per currency, every position plus the network's fees is zero.
        Map<String, Long> sums = new HashMap<>();
        for (JsonNode p : cycle.get("positions")) {
            long net = minor(p, "net");
            sums.merge(
                    p.get("currency").asString(), p.get("direction").asString().equals("PAY") ? -net : net, Long::sum);
        }
        for (JsonNode fee : cycle.get("networkFees")) {
            sums.merge(fee.get("currency").asString(), fee.get("amountMinor").asLong(), Long::sum);
        }
        assertThat(sums.values()).allMatch(sum -> sum == 0);
    }

    @Test
    void theSameKeyReturnsTheSameCycleAndRecordsSettleOnce() {
        clear(authorize(500), 500);
        String key = UUID.randomUUID().toString();

        HttpResponse<String> first = close(key);
        HttpResponse<String> again = close(key);
        JsonNode next = ApiClient.json(close(UUID.randomUUID().toString()));

        assertThat(again.headers().firstValue("Idempotent-Replayed")).contains("true");
        assertThat(ApiClient.json(again)).isEqualTo(ApiClient.json(first));
        assertThat(position(ApiClient.json(first), issuerCode)).isNotNull();
        assertThat(next.get("recordCount").asInt()).isZero();
    }

    @Test
    void feesRoundHalfUpPerRecord() {
        clear(authorize(250), 250); // interchange 0.5 cent → 1
        clear(authorize(249), 249); // 0.498 cent → 0

        JsonNode p = position(ApiClient.json(close(UUID.randomUUID().toString())), issuerCode);

        assertThat(minor(p, "interchange")).isEqualTo(1);
    }

    @Test
    void concurrentClosesWithOneKeyMakeOneCycle() throws Exception {
        clear(authorize(800), 800);
        String key = UUID.randomUUID().toString();
        var pool = java.util.concurrent.Executors.newFixedThreadPool(4);
        try {
            java.util.List<java.util.concurrent.Future<JsonNode>> closes = new java.util.ArrayList<>();
            for (int i = 0; i < 4; i++) {
                closes.add(pool.submit(() -> ApiClient.json(close(key))));
            }
            java.util.Set<String> ids = new java.util.HashSet<>();
            for (var c : closes) {
                ids.add(c.get().get("id").asString());
            }
            assertThat(ids).hasSize(1);
        } finally {
            pool.shutdown();
        }
    }

    @Test
    void closesRacingClearingSettleEveryRecordExactlyOnce() throws Exception {
        var pool = java.util.concurrent.Executors.newFixedThreadPool(6);
        try {
            java.util.List<java.util.concurrent.Future<?>> work = new java.util.ArrayList<>();
            for (int i = 0; i < 6; i++) {
                String auth = authorize(100 + i);
                long amount = 100 + i;
                work.add(pool.submit(() -> clear(auth, amount)));
                work.add(pool.submit(() -> close(UUID.randomUUID().toString())));
            }
            for (var w : work) {
                w.get();
            }
        } finally {
            pool.shutdown();
        }
        close(UUID.randomUUID().toString()); // whatever cleared after the last close

        Long unsettled =
                jdbc.queryForObject("SELECT count(*) FROM clearing_records WHERE cycle_id IS NULL", Long.class);
        Long ours = jdbc.queryForObject("""
                SELECT coalesce(sum(p.record_count), 0) FROM settlement_positions p JOIN members m ON m.id = p.member_id
                WHERE m.code = ?
                """, Long.class, issuerCode);
        assertThat(unsettled).isZero();
        assertThat(ours).isEqualTo(6); // each record in exactly one cycle
    }

    @Autowired
    SettlementCutoff cutoff;

    @Test
    void theCutOffClosesOncePerDay() {
        clear(authorize(400), 400);
        Long before = jdbc.queryForObject("SELECT count(*) FROM settlement_cycles", Long.class);

        cutoff.run();
        cutoff.run();

        Long after = jdbc.queryForObject("SELECT count(*) FROM settlement_cycles", Long.class);
        Long today = jdbc.queryForObject(
                "SELECT count(*) FROM settlement_cycles WHERE idempotency_key = 'cutoff-' || (now() AT TIME ZONE 'UTC')::date",
                Long.class);
        assertThat(today).isEqualTo(1);
        assertThat(after - before).isLessThanOrEqualTo(1); // 0 if another test class's run already closed today's
    }

    @Test
    void closingNeedsAnIdempotencyKey() {
        HttpResponse<String> response =
                api.post("/v1/settlement-cycles").bearer(OPERATOR_KEY).send();

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(ApiClient.json(response).get("code").asString()).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
    }

    @Test
    void theIssuerGetsItsReportOnlyAfterItsClearing() {
        clear(authorize(2_000), 2_000);
        close(UUID.randomUUID().toString());

        settlementOutbox.runOnce();
        assertThat(issuer.settlementReports()).isEmpty(); // its clearing is not delivered yet

        clearingOutbox.runOnce();
        settlementOutbox.runOnce();

        FakeIssuer.Received received = issuer.settlementReports().getFirst();
        ApiClient.ISSUER.assertRequestMatches(received.path(), received.raw());
        JsonNode report = received.body();
        assertThat(report.get("direction").asString()).isEqualTo("PAY");
        assertThat(report.get("net").get("amountMinor").asLong()).isEqualTo(2_000 - 4 + 0);
        JsonNode line = report.get("lines").get(0);
        assertThat(line.get("originalMessageId").asString())
                .isEqualTo(issuer.authorizations()
                        .getFirst()
                        .body()
                        .get("messageId")
                        .asString());
        assertThat(line.get("clearingId").asString())
                .isEqualTo(issuer.clearingBatches()
                        .getFirst()
                        .body()
                        .get("records")
                        .get(0)
                        .get("clearingId")
                        .asString());
    }

    @Test
    void theAcquirerReadsItsOwnReportsOnly() {
        String auth = authorize(3_000);
        clear(auth, 3_000);
        close(UUID.randomUUID().toString());

        JsonNode list = ApiClient.json(acquirer("/acquirer/v1/settlement-reports?limit=1", acquirerKey));
        JsonNode summary = list.get("data").get(0);
        assertThat(summary.has("lines")).isFalse();
        assertThat(summary.get("direction").asString()).isEqualTo("RECEIVE");

        JsonNode report = ApiClient.json(acquirer(
                "/acquirer/v1/settlement-reports/" + summary.get("reportId").asString(), acquirerKey));
        JsonNode line = report.get("lines").get(0);
        assertThat(line.get("originalMessageId").asString()).isEqualTo(auth);
        assertThat(line.get("recordId").asString()).isEqualTo("r-" + auth);
        assertThat(minor(report, "net")).isEqualTo(3_000 - 6 - 1);

        String otherKey = ApiClient.json(operator(
                        "/v1/members/acq-x" + UUID.randomUUID().toString().substring(0, 8), """
                        {"name": "Other", "role": "ACQUIRER"}
                        """))
                .get("issuedKey")
                .asString();
        HttpResponse<String> theirs = api.get("/acquirer/v1/settlement-reports/"
                        + summary.get("reportId").asString())
                .against(ApiClient.ACQUIRER)
                .bearer(otherKey)
                .send();
        assertThat(theirs.statusCode()).isEqualTo(404);
    }

    @Test
    void aRefundSettlesNegativeAndTheAcquirerPays() {
        String auth = authorize(10_000);
        clear(auth, 10_000);
        close(UUID.randomUUID().toString());
        refund(auth, 4_000);

        JsonNode cycle = ApiClient.json(close(UUID.randomUUID().toString()));

        // A refund of 4 000: interchange 8 goes back to the acquirer; fees are still charged (1 and 0).
        JsonNode acquirerPosition = position(cycle, acquirerCode);
        assertThat(minor(acquirerPosition, "gross")).isEqualTo(-4_000);
        assertThat(minor(acquirerPosition, "interchange")).isEqualTo(-8);
        assertThat(minor(acquirerPosition, "schemeFees")).isEqualTo(1);
        assertThat(minor(acquirerPosition, "net")).isEqualTo(4_000 - 8 + 1);
        assertThat(acquirerPosition.get("direction").asString()).isEqualTo("PAY");
        JsonNode issuerPosition = position(cycle, issuerCode);
        assertThat(minor(issuerPosition, "net")).isEqualTo(4_000 - 8 - 0);
        assertThat(issuerPosition.get("direction").asString()).isEqualTo("RECEIVE");
        assertThat(-minor(acquirerPosition, "net") + minor(issuerPosition, "net") + 1)
                .isZero();

        JsonNode report = ApiClient.json(acquirer(
                "/acquirer/v1/settlement-reports/"
                        + acquirerPosition.get("reportId").asString(),
                acquirerKey));
        JsonNode line = report.get("lines").get(0);
        assertThat(line.get("type").asString()).isEqualTo("REFUND");
        assertThat(minor(line, "amount")).isEqualTo(-4_000);
        assertThat(minor(line, "interchange")).isEqualTo(-8);
        assertThat(minor(line, "schemeFee")).isEqualTo(1);

        clearingOutbox.runOnce();
        settlementOutbox.runOnce();
        FakeIssuer.Received received = issuer.settlementReports().getLast();
        ApiClient.ISSUER.assertRequestMatches(received.path(), received.raw());
        assertThat(received.body().get("direction").asString()).isEqualTo("RECEIVE");
        assertThat(received.body().get("lines").get(0).get("type").asString()).isEqualTo("REFUND");
    }

    @Test
    void cyclesArePaginatedNewestFirst() {
        String first =
                ApiClient.json(close(UUID.randomUUID().toString())).get("id").asString();
        String second =
                ApiClient.json(close(UUID.randomUUID().toString())).get("id").asString();

        JsonNode page = ApiClient.json(
                api.get("/v1/settlement-cycles?limit=1").bearer(OPERATOR_KEY).send());
        assertThat(page.get("data").get(0).get("id").asString()).isEqualTo(second);
        JsonNode next = ApiClient.json(api.get("/v1/settlement-cycles?limit=1&cursor="
                        + page.get("nextCursor").asString())
                .bearer(OPERATOR_KEY)
                .send());
        assertThat(next.get("data").get(0).get("id").asString()).isEqualTo(first);
        assertThat(api.get("/v1/settlement-cycles/" + first)
                        .bearer(OPERATOR_KEY)
                        .send()
                        .statusCode())
                .isEqualTo(200);
    }

    // --- Helpers.

    private HttpResponse<String> operator(String path, String body) {
        ApiClient.Call call = api.put(path).bearer(OPERATOR_KEY);
        return body == null ? call.send() : call.body(body).send();
    }

    private HttpResponse<String> close(String key) {
        HttpResponse<String> response = api.post("/v1/settlement-cycles")
                .bearer(OPERATOR_KEY)
                .idempotencyKey(key)
                .send();
        assertThat(response.statusCode()).isEqualTo(201);
        return response;
    }

    private HttpResponse<String> acquirer(String path, String key) {
        HttpResponse<String> response =
                api.get(path).against(ApiClient.ACQUIRER).bearer(key).send();
        assertThat(response.statusCode()).isEqualTo(200);
        return response;
    }

    private String authorize(long amountMinor) {
        String id = "m-" + UUID.randomUUID();
        HttpResponse<String> response = api.post("/acquirer/v1/authorizations")
                .against(ApiClient.ACQUIRER)
                .bearer(acquirerKey)
                .body("""
                        {"messageId": "%s", "stan": "000001", "rrn": "000000000001", "pan": "%s00001234",
                         "expMonth": 12, "expYear": 2029, "amount": {"amountMinor": %d, "currency": "EUR"},
                         "entryMode": "CONTACTLESS",
                         "merchant": {"name": "Coffee Corner", "mcc": "5814", "city": "Lisboa", "country": "PT"},
                         "transmittedAt": "2026-12-07T10:00:00Z"}
                        """.formatted(id, bin, amountMinor))
                .send();
        assertThat(ApiClient.json(response).get("responseCode").asString()).isEqualTo("00");
        return id;
    }

    private void clear(String auth, long amountMinor) {
        HttpResponse<String> response = api.post("/acquirer/v1/clearing-batches")
                .against(ApiClient.ACQUIRER)
                .bearer(acquirerKey)
                .body("""
                        {"batchId": "b-%s", "records": [{"recordId": "r-%s", "originalMessageId": "%s",
                         "amount": {"amountMinor": %d, "currency": "EUR"}}]}
                        """.formatted(UUID.randomUUID(), auth, auth, amountMinor))
                .send();
        assertThat(ApiClient.json(response).get("records").get(0).get("status").asString())
                .isEqualTo("ACCEPTED");
    }

    private void refund(String auth, long amountMinor) {
        HttpResponse<String> response = api.post("/acquirer/v1/clearing-batches")
                .against(ApiClient.ACQUIRER)
                .bearer(acquirerKey)
                .body("""
                        {"batchId": "b-%s", "records": [{"recordId": "ref-%s", "originalMessageId": "%s",
                         "amount": {"amountMinor": %d, "currency": "EUR"}, "type": "REFUND"}]}
                        """.formatted(UUID.randomUUID(), UUID.randomUUID(), auth, amountMinor))
                .send();
        assertThat(ApiClient.json(response).get("records").get(0).get("status").asString())
                .isEqualTo("ACCEPTED");
    }

    private static JsonNode position(JsonNode cycle, String member) {
        for (JsonNode p : cycle.get("positions")) {
            if (p.get("member").asString().equals(member)) {
                return p;
            }
        }
        return null;
    }

    private static long minor(JsonNode node, String field) {
        return node.get(field).get("amountMinor").asLong();
    }
}
