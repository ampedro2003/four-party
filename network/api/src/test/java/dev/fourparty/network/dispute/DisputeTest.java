package dev.fourparty.network.dispute;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.network.ApiClient;
import dev.fourparty.network.IntegrationTest;
import dev.fourparty.network.clearing.ClearingOutboxWorker;
import dev.fourparty.network.routing.FakeIssuer;
import dev.fourparty.network.settlement.SettlementOutboxWorker;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;

/**
 * Disputes (C5; ADR 0036) end to end on the three interfaces: an issuer files on a sale cleared through
 * the acquirer interface, the acquirer polls and answers, the issuer answers a representment, the
 * operator rules; then a settlement cycle moves the money. Responses are checked against issuer-api,
 * acquirer and operator specs, and the updates pushed to the {@link FakeIssuer} against issuer.yaml.
 */
@IntegrationTest
class DisputeTest {

    static final String OPERATOR_KEY = "dev-operator-key-change-me";

    @LocalServerPort
    int port;

    @Autowired
    DisputeWorkers workers;

    @Autowired
    SettlementOutboxWorker settlementOutbox;

    @Autowired
    ClearingOutboxWorker clearingOutbox;

    @Autowired
    JdbcTemplate jdbc;

    ApiClient api;
    FakeIssuer issuer;
    String issuerCode;
    String acquirerCode;
    String bin;
    String issuerKey;
    String acquirerKey;

    @BeforeEach
    void setUp() throws Exception {
        api = new ApiClient(port);
        closeCycle(); // sweep up other tests' records
        quietOutboxes();
        issuer = new FakeIssuer();
        int n = ThreadLocalRandom.current().nextInt(1_000_000);
        issuerCode = "iss-d" + n;
        acquirerCode = "acq-d" + n;
        bin = "6" + String.format("%07d", n);
        api.put("/v1/members/" + issuerCode)
                .bearer(OPERATOR_KEY)
                .body("""
                        {"name": "Issuer", "role": "ISSUER", "endpoint": "%s", "outboundKey": "issuer-outbound-key-0123"}
                        """.formatted(issuer.endpoint()))
                .send();
        api.put("/v1/members/" + issuerCode + "/bins/" + bin)
                .bearer(OPERATOR_KEY)
                .send();
        issuerKey = issuedKey(issuerCode);
        api.put("/v1/members/" + acquirerCode)
                .bearer(OPERATOR_KEY)
                .body("{\"name\": \"Acquirer\", \"role\": \"ACQUIRER\"}")
                .send();
        acquirerKey = issuedKey(acquirerCode);
        api.put("/v1/members/" + acquirerCode + "/disputes")
                .bearer(OPERATOR_KEY)
                .send();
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
        jdbc.update(
                "UPDATE dispute_notifications SET status = 'DELIVERED', delivered_at = now() WHERE status = 'PENDING'");
    }

    @Test
    void aChargebackTheAcquirerAcceptsSettlesBackToTheIssuer() {
        String auth = authorizeAndClear(10_000);

        HttpResponse<String> filed = file("d-1", auth, 4_000, "NOT_RECEIVED");
        assertThat(filed.statusCode()).isEqualTo(201);
        JsonNode dispute = ApiClient.json(filed);
        String id = dispute.get("id").asString();
        assertThat(id).startsWith("dsp_");
        assertThat(dispute.get("status").asString()).isEqualTo("OPEN");
        assertThat(dispute.get("issuerDisputeId").asString()).isEqualTo("d-1");
        assertThat(dispute.get("originalMessageId").asString()).startsWith("nw-");
        assertThat(dispute.has("respondBy")).isTrue();

        // The acquirer sees it by polling, under its own message id.
        JsonNode changes = ApiClient.json(acquirerGet("/acquirer/v1/disputes?after=0&limit=200"));
        JsonNode seen = find(changes.get("data"), id);
        assertThat(seen.get("originalMessageId").asString()).isEqualTo(auth);
        assertThat(seen.get("issuerId").asString()).isEqualTo(issuerCode);
        assertThat(seen.has("issuerDisputeId")).isFalse();
        long after = changes.get("nextAfter").asLong();
        assertThat(ApiClient.json(acquirerGet("/acquirer/v1/disputes?after=" + after))
                        .get("data")
                        .size())
                .isZero();

        JsonNode accepted = ApiClient.json(acquirerPost("/acquirer/v1/disputes/" + id + "/acceptance", null, 200));
        assertThat(accepted.get("status").asString()).isEqualTo("CLOSED");
        assertThat(accepted.get("outcome").asString()).isEqualTo("ISSUER_WON");
        assertThat(accepted.get("closedReason").asString()).isEqualTo("ACQUIRER_ACCEPTED");
        assertThat(accepted.has("respondBy")).isFalse();
        // Repeating returns it as it is; representing now is too late.
        acquirerPost("/acquirer/v1/disputes/" + id + "/acceptance", null, 200);
        assertThat(code(acquirerPost("/acquirer/v1/disputes/" + id + "/representment", "{\"evidence\": \"x\"}", 409)))
                .isEqualTo("INVALID_TRANSITION");
        // The change shows up after the last poll.
        assertThat(find(
                                ApiClient.json(acquirerGet("/acquirer/v1/disputes?after=" + after))
                                        .get("data"),
                                id)
                        .get("status")
                        .asString())
                .isEqualTo("CLOSED");

        // The issuer hears of the closure it didn't make, once.
        assertThat(workers.deliverOnce()).isGreaterThanOrEqualTo(1);
        assertThat(issuer.disputeUpdates()).hasSize(1);
        FakeIssuer.Received update = issuer.disputeUpdates().getFirst();
        ApiClient.ISSUER.assertRequestMatches(update.path(), update.raw());
        assertThat(update.body().get("event").asString()).isEqualTo("CLOSED");
        assertThat(update.body().get("dispute").get("id").asString()).isEqualTo(id);
        assertThat(workers.deliverOnce()).isZero();

        // Settlement: the sale and the chargeback, the chargeback with no interchange and no fees.
        JsonNode cycle = closeCycle();
        JsonNode report = acquirerReport(cycle);
        JsonNode chargeback = line(report, "CHARGEBACK");
        assertThat(chargeback.get("amount").get("amountMinor").asLong()).isEqualTo(-4_000);
        assertThat(chargeback.get("interchange").get("amountMinor").asLong()).isZero();
        assertThat(chargeback.get("schemeFee").get("amountMinor").asLong()).isZero();
        assertThat(chargeback.get("disputeId").asString()).isEqualTo(id);
        assertThat(report.get("gross").get("amountMinor").asLong()).isEqualTo(6_000);
        // Sale fees only: interchange 20, the acquirer's fee 2.
        assertThat(report.get("net").get("amountMinor").asLong()).isEqualTo(6_000 - 20 - 2);

        assertThat(settlementOutbox.runOnce()).isGreaterThanOrEqualTo(1);
        FakeIssuer.Received pushed = issuer.settlementReports().getLast();
        ApiClient.ISSUER.assertRequestMatches(pushed.path(), pushed.raw());
        assertThat(line(pushed.body(), "CHARGEBACK")
                        .get("amount")
                        .get("amountMinor")
                        .asLong())
                .isEqualTo(-4_000);
    }

    @Test
    void aRepresentmentEscalatedToArbitrationMovesTheMoneyThreeTimes() {
        String auth = authorizeAndClear(5_000);
        String id = ApiClient.json(file("d-2", auth, 5_000, "FRAUD")).get("id").asString();

        JsonNode represented = ApiClient.json(acquirerPost(
                "/acquirer/v1/disputes/" + id + "/representment", "{\"evidence\": \"Signed receipt\"}", 200));
        assertThat(represented.get("status").asString()).isEqualTo("REPRESENTED");
        assertThat(represented.get("evidence").asString()).isEqualTo("Signed receipt");
        // The same evidence again is a repeat; other evidence is not.
        acquirerPost("/acquirer/v1/disputes/" + id + "/representment", "{\"evidence\": \"Signed receipt\"}", 200);
        acquirerPost("/acquirer/v1/disputes/" + id + "/representment", "{\"evidence\": \"Other\"}", 409);

        workers.deliverOnce();
        assertThat(issuer.disputeUpdates().getFirst().body().get("event").asString())
                .isEqualTo("REPRESENTED");

        // Only the operator rules, and only in arbitration.
        assertThat(api.post("/v1/disputes/" + id + "/ruling")
                        .bearer(OPERATOR_KEY)
                        .body("{\"outcome\": \"ISSUER_WON\"}")
                        .send()
                        .statusCode())
                .isEqualTo(409);
        JsonNode escalated = ApiClient.json(issuerPost("/issuer/v1/disputes/" + id + "/escalation", 200));
        assertThat(escalated.get("status").asString()).isEqualTo("ARBITRATION");
        issuerPost("/issuer/v1/disputes/" + id + "/escalation", 200);
        assertThat(code(issuerPost("/issuer/v1/disputes/" + id + "/acceptance", 409)))
                .isEqualTo("INVALID_TRANSITION");

        JsonNode listed = ApiClient.json(api.get("/v1/disputes?status=ARBITRATION&limit=200")
                .bearer(OPERATOR_KEY)
                .send());
        assertThat(find(listed.get("data"), id).get("acquirerId").asString()).isEqualTo(acquirerCode);

        JsonNode ruled = ApiClient.json(api.post("/v1/disputes/" + id + "/ruling")
                .bearer(OPERATOR_KEY)
                .body("{\"outcome\": \"ISSUER_WON\"}")
                .send());
        assertThat(ruled.get("closedReason").asString()).isEqualTo("ARBITRATION");
        assertThat(api.post("/v1/disputes/" + id + "/ruling")
                        .bearer(OPERATOR_KEY)
                        .body("{\"outcome\": \"ISSUER_WON\"}")
                        .send()
                        .statusCode())
                .isEqualTo(200);
        assertThat(api.post("/v1/disputes/" + id + "/ruling")
                        .bearer(OPERATOR_KEY)
                        .body("{\"outcome\": \"ACQUIRER_WON\"}")
                        .send()
                        .statusCode())
                .isEqualTo(409);
        workers.deliverOnce();
        assertThat(issuer.disputeUpdates().getLast().body().get("event").asString())
                .isEqualTo("CLOSED");

        // −5 000 (chargeback) + 5 000 (representment) − 5 000 (arbitration): the issuer won it back.
        JsonNode report = acquirerReport(closeCycle());
        assertThat(line(report, "CHARGEBACK").get("amount").get("amountMinor").asLong())
                .isEqualTo(-5_000);
        assertThat(line(report, "REPRESENTMENT")
                        .get("amount")
                        .get("amountMinor")
                        .asLong())
                .isEqualTo(5_000);
        assertThat(line(report, "ARBITRATION").get("amount").get("amountMinor").asLong())
                .isEqualTo(-5_000);
        assertThat(report.get("gross").get("amountMinor").asLong()).isZero();
    }

    @Test
    void theIssuerAcceptingARepresentmentLeavesTheMoneyWithTheAcquirer() {
        String auth = authorizeAndClear(3_000);
        String id = ApiClient.json(file("d-3", auth, 3_000, "NOT_AS_DESCRIBED"))
                .get("id")
                .asString();
        acquirerPost("/acquirer/v1/disputes/" + id + "/representment", "{\"evidence\": \"As described\"}", 200);

        JsonNode closed = ApiClient.json(issuerPost("/issuer/v1/disputes/" + id + "/acceptance", 200));

        assertThat(closed.get("outcome").asString()).isEqualTo("ACQUIRER_WON");
        assertThat(closed.get("closedReason").asString()).isEqualTo("ISSUER_ACCEPTED");
        JsonNode report = acquirerReport(closeCycle());
        assertThat(report.get("gross").get("amountMinor").asLong()).isEqualTo(3_000);
        // Once the acquirer won, the sale can be refunded again.
        assertThat(refund(auth, 3_000)).isEqualTo("ACCEPTED");
    }

    @Test
    void anAcquirerThatDoesNotTakeDisputesCantBeDisputed() {
        String auth = authorizeAndClear(1_000);
        JsonNode off = ApiClient.json(api.delete("/v1/members/" + acquirerCode + "/disputes")
                .bearer(OPERATOR_KEY)
                .send());
        assertThat(off.get("disputesEnabled").asBoolean()).isFalse();

        HttpResponse<String> refused = file("d-20", auth, 1_000, "FRAUD");

        assertThat(refused.statusCode()).isEqualTo(422);
        assertThat(code(refused)).isEqualTo("DISPUTES_NOT_SUPPORTED");
        assertThat(api.put("/v1/members/" + issuerCode + "/disputes")
                        .bearer(OPERATOR_KEY)
                        .send()
                        .statusCode())
                .isEqualTo(409);
    }

    @Test
    void filingIsIdempotentByTheIssuersId() {
        String auth = authorizeAndClear(2_000);

        HttpResponse<String> first = file("d-4", auth, 1_000, "DUPLICATE");
        HttpResponse<String> again = file("d-4", auth, 1_000, "DUPLICATE");
        HttpResponse<String> changed = file("d-4", auth, 999, "DUPLICATE");

        assertThat(again.statusCode()).isEqualTo(201);
        assertThat(again.headers().firstValue("Idempotent-Replayed")).contains("true");
        assertThat(ApiClient.json(again).get("id"))
                .isEqualTo(ApiClient.json(first).get("id"));
        assertThat(changed.statusCode()).isEqualTo(422);
        assertThat(code(changed)).isEqualTo("DISPUTE_ID_REUSED");
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM clearing_records WHERE type = 'CHARGEBACK' AND authorization_id = ?",
                        Long.class,
                        UUID.fromString(ApiClient.json(first)
                                .get("originalMessageId")
                                .asString()
                                .substring(3))))
                .isEqualTo(1);
    }

    @Test
    void onlyWhatIsLeftOfAClearedSaleCanBeDisputedOrRefunded() {
        String auth = authorizeAndClear(10_000);
        String nw = issuerMessageId(auth);
        assertThat(refund(auth, 3_000)).isEqualTo("ACCEPTED");

        HttpResponse<String> tooMuch = file("d-5", auth, 7_001, "FRAUD");
        assertThat(tooMuch.statusCode()).isEqualTo(422);
        assertThat(code(tooMuch)).isEqualTo("DISPUTE_EXCEEDS_CLEARED");
        assertThat(file("d-6", auth, 7_000, "FRAUD").statusCode()).isEqualTo(201);
        assertThat(code(file("d-7", auth, 1, "FRAUD"))).isEqualTo("DISPUTE_EXCEEDS_CLEARED");
        // A refund can't stack on a chargeback: the cardholder would get the money twice.
        assertThat(refund(auth, 1)).isEqualTo("REFUND_EXCEEDS_CLEARED");

        // Not cleared, unknown, another currency, another issuer's: nothing to dispute.
        String uncleared = authorize(1_000);
        assertThat(code(file("d-8", uncleared, 1_000, "FRAUD"))).isEqualTo("NOT_CLEARED");
        assertThat(code(issuer(
                        "/issuer/v1/disputes", body("d-9", "nw-" + UUID.randomUUID(), 1, "EUR", "FRAUD"), issuerKey)))
                .isEqualTo("NOT_CLEARED");
        assertThat(issuer("/issuer/v1/disputes", body("d-10", nw, 1, "USD", "FRAUD"), issuerKey)
                        .statusCode())
                .isEqualTo(400);
        String otherIssuer = "iss-o" + ThreadLocalRandom.current().nextInt(1_000_000);
        api.put("/v1/members/" + otherIssuer).bearer(OPERATOR_KEY).body("""
                        {"name": "Other", "role": "ISSUER", "endpoint": "http://localhost:1", "outboundKey": "other-outbound-key-0123"}
                        """).send();
        String otherKey = issuedKey(otherIssuer);
        assertThat(code(issuer("/issuer/v1/disputes", body("d-11", nw, 1, "EUR", "FRAUD"), otherKey)))
                .isEqualTo("NOT_CLEARED");
    }

    @Test
    void concurrentFilingsNeverTakeMoreThanWasCleared() throws Exception {
        String auth = authorizeAndClear(5_000);
        var pool = Executors.newFixedThreadPool(8);
        List<Future<Integer>> filings = new ArrayList<>();
        try {
            for (int i = 0; i < 8; i++) {
                String disputeId = "c-" + i;
                filings.add(
                        pool.submit(() -> file(disputeId, auth, 5_000, "FRAUD").statusCode()));
            }
            int created = 0;
            for (Future<Integer> f : filings) {
                created += f.get() == 201 ? 1 : 0;
            }
            assertThat(created).isEqualTo(1);
        } finally {
            pool.shutdown();
        }
    }

    @Test
    void aSideThatMissesItsDeadlineLoses() {
        String quietAcquirer = ApiClient.json(file("d-12", authorizeAndClear(1_000), 1_000, "FRAUD"))
                .get("id")
                .asString();
        String quietIssuer = ApiClient.json(file("d-13", authorizeAndClear(1_000), 1_000, "FRAUD"))
                .get("id")
                .asString();
        acquirerPost("/acquirer/v1/disputes/" + quietIssuer + "/representment", "{\"evidence\": \"Receipt\"}", 200);
        jdbc.update(
                "UPDATE disputes SET respond_by = now() - interval '1 second' WHERE issuer_id = (SELECT id FROM members WHERE code = ?)",
                issuerCode);

        assertThat(workers.closeLapsedOnce()).isGreaterThanOrEqualTo(2);

        JsonNode a = ApiClient.json(issuerGet("/issuer/v1/disputes/" + quietAcquirer));
        assertThat(a.get("outcome").asString()).isEqualTo("ISSUER_WON");
        assertThat(a.get("closedReason").asString()).isEqualTo("ACQUIRER_LATE");
        JsonNode b = ApiClient.json(issuerGet("/issuer/v1/disputes/" + quietIssuer));
        assertThat(b.get("outcome").asString()).isEqualTo("ACQUIRER_WON");
        assertThat(b.get("closedReason").asString()).isEqualTo("ISSUER_LATE");
        // Late answers change nothing.
        acquirerPost("/acquirer/v1/disputes/" + quietAcquirer + "/representment", "{\"evidence\": \"x\"}", 409);
        issuerPost("/issuer/v1/disputes/" + quietIssuer + "/escalation", 409);
    }

    @Test
    void anIssuersReportWaitsForTheDisputeUpdatesBehindIt() {
        String id = ApiClient.json(file("d-14", authorizeAndClear(2_000), 2_000, "FRAUD"))
                .get("id")
                .asString();
        acquirerPost("/acquirer/v1/disputes/" + id + "/representment", "{\"evidence\": \"Receipt\"}", 200);
        closeCycle();

        issuer.mode = FakeIssuer.Mode.ERROR;
        workers.deliverOnce(); // the REPRESENTED update fails
        issuer.mode = FakeIssuer.Mode.APPROVE;
        settlementOutbox.runOnce();
        assertThat(issuer.settlementReports()).isEmpty();

        jdbc.update(
                "UPDATE dispute_notifications SET next_attempt_at = now() - interval '1 second' WHERE status = 'PENDING'");
        workers.deliverOnce();
        settlementOutbox.runOnce();
        assertThat(issuer.settlementReports()).hasSize(1);
    }

    @Test
    void eachSideSeesOnlyItsOwnDisputesWithItsOwnKey() {
        String id = ApiClient.json(file("d-15", authorizeAndClear(1_000), 1_000, "CANCELLED"))
                .get("id")
                .asString();

        assertThat(issuer("/issuer/v1/disputes", body("d-16", "nw-x", 1, "EUR", "FRAUD"), acquirerKey)
                        .statusCode())
                .isEqualTo(401);
        assertThat(api.get("/acquirer/v1/disputes")
                        .against(ApiClient.ACQUIRER)
                        .bearer(issuerKey)
                        .send()
                        .statusCode())
                .isEqualTo(401);
        assertThat(api.get("/issuer/v1/disputes/" + id)
                        .withoutContractCheck()
                        .bearer(OPERATOR_KEY)
                        .send()
                        .statusCode())
                .isEqualTo(401);
        String otherAcquirer = "acq-o" + ThreadLocalRandom.current().nextInt(1_000_000);
        api.put("/v1/members/" + otherAcquirer)
                .bearer(OPERATOR_KEY)
                .body("{\"name\": \"Other\", \"role\": \"ACQUIRER\"}")
                .send();
        assertThat(api.get("/acquirer/v1/disputes/" + id)
                        .against(ApiClient.ACQUIRER)
                        .bearer(issuedKey(otherAcquirer))
                        .send()
                        .statusCode())
                .isEqualTo(404);
        assertThat(api.get("/v1/disputes/" + id).bearer(OPERATOR_KEY).send().statusCode())
                .isEqualTo(200);
    }

    @Test
    void anAcquirerCantBlockARulingByTakingTheDisputeRecordsId() {
        String auth = authorizeAndClear(4_000);
        String other = authorizeAndClear(1_000);
        String id = ApiClient.json(file("d-17", auth, 4_000, "FRAUD")).get("id").asString();
        acquirerPost("/acquirer/v1/disputes/" + id + "/representment", "{\"evidence\": \"Receipt\"}", 200);
        issuerPost("/issuer/v1/disputes/" + id + "/escalation", 200);

        // The acquirer clears a 1-cent refund under the id the arbitration record will have.
        JsonNode squat = ApiClient.json(api.post("/acquirer/v1/clearing-batches")
                        .against(ApiClient.ACQUIRER)
                        .bearer(acquirerKey)
                        .body("""
                                {"batchId": "b-%s", "records": [{"recordId": "%s-arbitration", "originalMessageId": "%s",
                                 "amount": {"amountMinor": 1, "currency": "EUR"}, "type": "REFUND"}]}
                                """.formatted(UUID.randomUUID(), id, other))
                        .send())
                .get("records")
                .get(0);
        assertThat(squat.get("status").asString()).isEqualTo("ACCEPTED");

        HttpResponse<String> ruled = api.post("/v1/disputes/" + id + "/ruling")
                .bearer(OPERATOR_KEY)
                .body("{\"outcome\": \"ISSUER_WON\"}")
                .send();
        assertThat(ruled.statusCode()).isEqualTo(200);
        assertThat(line(acquirerReport(closeCycle()), "ARBITRATION")
                        .get("amount")
                        .get("amountMinor")
                        .asLong())
                .isEqualTo(-4_000);
    }

    @Test
    void aRefundRacingAFilingNeverLetsBothTakeTheLastEuro() throws Exception {
        for (int round = 0; round < 5; round++) {
            String auth = authorizeAndClear(1_000);
            String disputeId = "race-" + round;
            var pool = Executors.newFixedThreadPool(2);
            try {
                Future<Integer> filing =
                        pool.submit(() -> file(disputeId, auth, 1_000, "FRAUD").statusCode());
                Future<String> refunded = pool.submit(() -> refund(auth, 1_000));
                boolean filed = filing.get() == 201;
                boolean refundAccepted = refunded.get().equals("ACCEPTED");
                assertThat(filed && refundAccepted).as("round %d", round).isFalse();
                assertThat(filed || refundAccepted).as("round %d", round).isTrue();
            } finally {
                pool.shutdown();
            }
        }
    }

    @Test
    void racingAnswersLeaveOneOutcomeAndOneRecord() throws Exception {
        String auth = authorizeAndClear(2_000);
        String id = ApiClient.json(file("d-18", auth, 2_000, "FRAUD")).get("id").asString();
        var pool = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> accept = pool.submit(() -> api.post("/acquirer/v1/disputes/" + id + "/acceptance")
                    .against(ApiClient.ACQUIRER)
                    .bearer(acquirerKey)
                    .send()
                    .statusCode());
            Future<Integer> represent = pool.submit(() -> api.post("/acquirer/v1/disputes/" + id + "/representment")
                    .against(ApiClient.ACQUIRER)
                    .bearer(acquirerKey)
                    .body("{\"evidence\": \"Receipt\"}")
                    .send()
                    .statusCode());
            assertThat(List.of(accept.get(), represent.get())).containsExactlyInAnyOrder(200, 409);
        } finally {
            pool.shutdown();
        }
        long representments = jdbc.queryForObject(
                "SELECT count(*) FROM clearing_records WHERE type = 'REPRESENTMENT' AND authorization_id = ?",
                Long.class,
                UUID.fromString(issuerMessageId(auth).substring(3)));
        String status = ApiClient.json(issuerGet("/issuer/v1/disputes/" + id))
                .get("status")
                .asString();
        assertThat(representments).isEqualTo(status.equals("REPRESENTED") ? 1 : 0);
    }

    @Test
    void anAnswerAfterTheDeadlineIsRefusedEvenBeforeTheSweeper() {
        String id = ApiClient.json(file("d-19", authorizeAndClear(1_000), 1_000, "FRAUD"))
                .get("id")
                .asString();
        jdbc.update(
                "UPDATE disputes SET respond_by = now() - interval '1 second' WHERE id = ?",
                dev.fourparty.network.web.PublicId.decode("dsp", id).orElseThrow());

        assertThat(code(acquirerPost("/acquirer/v1/disputes/" + id + "/representment", "{\"evidence\": \"x\"}", 409)))
                .isEqualTo("INVALID_TRANSITION");
        assertThat(ApiClient.json(issuerGet("/issuer/v1/disputes/" + id))
                        .get("status")
                        .asString())
                .isEqualTo("OPEN");
    }

    // --- Helpers.

    private String issuedKey(String member) {
        return ApiClient.json(api.post("/v1/members/" + member + "/key-rotations")
                        .bearer(OPERATOR_KEY)
                        .send())
                .get("issuedKey")
                .asString();
    }

    private JsonNode closeCycle() {
        HttpResponse<String> response = api.post("/v1/settlement-cycles")
                .bearer(OPERATOR_KEY)
                .idempotencyKey(UUID.randomUUID().toString())
                .send();
        assertThat(response.statusCode()).isEqualTo(201);
        return ApiClient.json(response);
    }

    private JsonNode acquirerReport(JsonNode cycle) {
        for (JsonNode p : cycle.get("positions")) {
            if (p.get("member").asString().equals(acquirerCode)) {
                return ApiClient.json(acquirerGet(
                        "/acquirer/v1/settlement-reports/" + p.get("reportId").asString()));
            }
        }
        throw new AssertionError("No position for " + acquirerCode);
    }

    private static JsonNode line(JsonNode report, String type) {
        for (JsonNode l : report.get("lines")) {
            if (l.has("type") && l.get("type").asString().equals(type)) {
                return l;
            }
        }
        throw new AssertionError("No " + type + " line");
    }

    private static JsonNode find(JsonNode disputes, String id) {
        for (JsonNode d : disputes) {
            if (d.get("id").asString().equals(id)) {
                return d;
            }
        }
        throw new AssertionError("No dispute " + id);
    }

    private static String code(HttpResponse<String> response) {
        return ApiClient.json(response).get("code").asString();
    }

    private String issuerMessageId(String acquirerMessageId) {
        return "nw-"
                + jdbc.queryForObject(
                        "SELECT id FROM authorizations WHERE acquirer_message_id = ?", UUID.class, acquirerMessageId);
    }

    private static String body(String disputeId, String messageId, long amount, String currency, String reason) {
        return """
                {"issuerDisputeId": "%s", "originalMessageId": "%s", "amount": {"amountMinor": %d, "currency": "%s"},
                 "reasonCode": "%s", "note": "Cardholder says so"}
                """.formatted(disputeId, messageId, amount, currency, reason);
    }

    private HttpResponse<String> file(String disputeId, String auth, long amount, String reason) {
        return issuer("/issuer/v1/disputes", body(disputeId, issuerMessageId(auth), amount, "EUR", reason), issuerKey);
    }

    private HttpResponse<String> issuer(String path, String body, String key) {
        return api.post(path)
                .against(ApiClient.ISSUER_API)
                .bearer(key)
                .body(body)
                .send();
    }

    private HttpResponse<String> issuerGet(String path) {
        HttpResponse<String> response =
                api.get(path).against(ApiClient.ISSUER_API).bearer(issuerKey).send();
        assertThat(response.statusCode()).isEqualTo(200);
        return response;
    }

    private HttpResponse<String> issuerPost(String path, int status) {
        HttpResponse<String> response =
                api.post(path).against(ApiClient.ISSUER_API).bearer(issuerKey).send();
        assertThat(response.statusCode()).isEqualTo(status);
        return response;
    }

    private HttpResponse<String> acquirerGet(String path) {
        HttpResponse<String> response =
                api.get(path).against(ApiClient.ACQUIRER).bearer(acquirerKey).send();
        assertThat(response.statusCode()).isEqualTo(200);
        return response;
    }

    private HttpResponse<String> acquirerPost(String path, String body, int status) {
        ApiClient.Call call = api.post(path).against(ApiClient.ACQUIRER).bearer(acquirerKey);
        HttpResponse<String> response =
                body == null ? call.send() : call.body(body).send();
        assertThat(response.statusCode()).isEqualTo(status);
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

    private String authorizeAndClear(long amountMinor) {
        String auth = authorize(amountMinor);
        assertThat(clearing(auth, amountMinor, "SALE")).isEqualTo("ACCEPTED");
        clearingOutbox.runOnce(); // the issuer has the sale before it disputes it
        return auth;
    }

    private String refund(String auth, long amountMinor) {
        return clearing(auth, amountMinor, "REFUND");
    }

    /** The record's status, or its rejection reason. */
    private String clearing(String auth, long amountMinor, String type) {
        JsonNode record = ApiClient.json(api.post("/acquirer/v1/clearing-batches")
                        .against(ApiClient.ACQUIRER)
                        .bearer(acquirerKey)
                        .body("""
                                {"batchId": "b-%s", "records": [{"recordId": "r-%s", "originalMessageId": "%s",
                                 "amount": {"amountMinor": %d, "currency": "EUR"}, "type": "%s"}]}
                                """.formatted(UUID.randomUUID(), UUID.randomUUID(), auth, amountMinor, type))
                        .send())
                .get("records")
                .get(0);
        return record.get("status").asString().equals("ACCEPTED")
                ? "ACCEPTED"
                : record.get("reason").asString();
    }
}
