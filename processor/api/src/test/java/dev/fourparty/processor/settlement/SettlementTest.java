package dev.fourparty.processor.settlement;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.processor.ApiClient;
import dev.fourparty.processor.IntegrationTest;
import dev.fourparty.processor.payment.FakeNetwork;
import dev.fourparty.processor.web.PublicId;
import java.net.http.HttpResponse;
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
 * Capture, clearing, settlement intake and payouts end to end (PR5 design; ADR 0031), against a network
 * over real HTTP ({@link FakeNetwork}) whose requests are checked against acquirer.yaml, and responses
 * checked against payments.yaml and admin.yaml. Every test ends with the ledger's invariants.
 */
@IntegrationTest
class SettlementTest {

    static final String OPERATOR_KEY = "dev-operator-key-change-me";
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
    JdbcTemplate jdbc;

    ApiClient api;
    String key;
    UUID merchantId;

    @BeforeEach
    void setUp() {
        NETWORK.reset();
        api = new ApiClient(port);
        String code = "shop-" + ThreadLocalRandom.current().nextInt(1_000_000_000);
        merchantId = PublicId.decode(
                        PublicId.MERCHANT,
                        ApiClient.json(api.put("/admin/v1/merchants/" + code)
                                        .bearer(OPERATOR_KEY)
                                        .body("""
                                                {"name": "Coffee Corner", "mcc": "5814", "city": "Lisboa", "country": "PT"}
                                                """)
                                        .send())
                                .get("id")
                                .asString())
                .orElseThrow();
        key = ApiClient.json(api.put("/admin/v1/merchants/" + code + "/api-keys/till")
                        .bearer(OPERATOR_KEY)
                        .send())
                .get("key")
                .asString();
    }

    @AfterEach
    void moneyStillAddsUp() {
        assertThat(NETWORK.specViolations).isEmpty();
        // Leave nothing half-done for the next test: answer any open run, book any report.
        NETWORK.reset();
        for (int i = 0; i < 5 && !clearingRun().isEmpty(); i++) {
            // one batch per call
        }
        poll();
        assertThat(jdbc.queryForObject("SELECT coalesce(sum(amount_minor), 0) FROM ledger_entries", Long.class))
                .isZero();
        // Merchants are paid everything they are owed, at once; refunds may leave them owing (ADR 0033).
        assertThat(jdbc.queryForList("""
                SELECT a.id FROM ledger_accounts a JOIN ledger_entries e ON e.account_id = a.id
                WHERE a.kind = 'MERCHANT' GROUP BY a.id HAVING sum(e.amount_minor) > 0
                """, UUID.class)).isEmpty();
        // Every succeeded refund is in exactly one line, for minus its amount.
        assertThat(jdbc.queryForList("""
                SELECT r.id FROM refunds r
                WHERE r.status = 'SUCCEEDED' AND 1 <> (
                    SELECT count(*) FROM settlement_lines l
                    WHERE l.refund_id = r.id AND l.amount_minor = -r.amount_minor)
                """, UUID.class)).isEmpty();
        // Refunds never exceed what was captured.
        assertThat(jdbc.queryForList("""
                SELECT p.id FROM payments p
                WHERE (SELECT coalesce(sum(r.amount_minor), 0) FROM refunds r
                       WHERE r.payment_id = p.id AND r.status <> 'FAILED') > coalesce(p.captured_amount_minor, 0)
                """, UUID.class)).isEmpty();
        // Every settled payment is in exactly one paid-out line, for its captured amount.
        assertThat(jdbc.queryForList("""
                SELECT p.id FROM payments p
                WHERE p.status = 'SETTLED' AND 1 <> (
                    SELECT count(*) FROM settlement_lines l
                    WHERE l.payment_id = p.id AND l.amount_minor = p.captured_amount_minor)
                """, UUID.class)).isEmpty();
        // The bank account moved by what the network paid in and what was paid out.
        assertThat(jdbc.queryForObject("""
                SELECT (SELECT coalesce(sum(e.amount_minor), 0) FROM ledger_entries e
                        JOIN ledger_accounts a ON a.id = e.account_id WHERE a.internal_code = 'SETTLEMENT_BANK_EUR')
                     - (SELECT coalesce(sum(amount_minor), 0) FROM payouts)
                     + (SELECT coalesce(sum(CASE direction WHEN 'RECEIVE' THEN net_minor ELSE -net_minor END), 0)
                        FROM settlement_reports)
                """, Long.class)).isZero();
    }

    @Test
    void capturedPaymentsAreClearedSettledAndPaidOut() {
        String a = capture(authorize(1_000), null);
        String b = capture(authorize(2_500), null);

        JsonNode runs = clearingRun();

        assertThat(runs.get(0).get("status").asString()).isEqualTo("ANSWERED");
        JsonNode records = NETWORK.clearingBatches().getLast().body().get("records");
        assertThat(recordIds(records)).contains("pay-" + uuid(a), "pay-" + uuid(b));
        assertThat(payment(a).get("clearing").get("status").asString()).isEqualTo("ACCEPTED");
        assertThat(payment(a).get("status").asString()).isEqualTo("CAPTURED");

        String report = NETWORK.settleAll();
        JsonNode booked = poll();

        assertThat(booked.toString()).contains(report).contains("MATCHED");
        assertThat(payment(a).get("status").asString()).isEqualTo("SETTLED");
        assertThat(payment(b).get("settledAt")).isNotNull();
        JsonNode payouts =
                ApiClient.json(api.get("/v1/payouts").bearer(key).send()).get("data");
        assertThat(payouts).hasSize(1);
        // 1.40% each, rounded half up: 14 and 35.
        assertThat(payouts.get(0).get("amount").get("amountMinor").asLong()).isEqualTo(986 + 2_465);
        assertThat(payouts.get(0).get("paymentCount").asInt()).isEqualTo(2);
        JsonNode payout =
                ApiClient.json(api.get("/v1/payouts/" + payouts.get(0).get("id").asString())
                        .bearer(key)
                        .send());
        assertThat(payout.get("payments")).hasSize(2);
        assertThat(payout.get("payments").toString())
                .contains("\"amountMinor\":14")
                .contains("\"amountMinor\":35");
    }

    @Test
    void aPartialCaptureClearsOnlyWhatWasCaptured() {
        String id = authorize(1_000);

        assertThat(captureCall(id, UUID.randomUUID().toString(), 1_001).statusCode())
                .isEqualTo(422);
        String captureKey = UUID.randomUUID().toString();
        assertThat(captureCall(id, captureKey, 600).statusCode()).isEqualTo(200);
        assertThat(captureCall(id, captureKey, 700).statusCode()).isEqualTo(422);
        assertThat(captureCall(id, captureKey, 600).headers().firstValue("Idempotent-Replayed"))
                .hasValue("true");
        assertThat(payment(id).get("capturedAmount").get("amountMinor").asLong())
                .isEqualTo(600);

        clearingRun();

        JsonNode record = recordFor(id);
        assertThat(record.get("amount").get("amountMinor").asLong()).isEqualTo(600);
        assertThat(record.get("originalMessageId").asString()).isEqualTo("pay-" + uuid(id));
    }

    @Test
    void aBatchWithNoAnswerIsSentAgainUnchanged() {
        String id = capture(authorize(800), null);
        NETWORK.clearingMode = FakeNetwork.ClearingMode.ERROR;

        assertThat(clearingRun().get(0).get("status").asString()).isEqualTo("SUBMITTED");
        assertThat(payment(id).get("clearing").get("status").asString()).isEqualTo("SUBMITTED");
        String later = capture(authorize(900), null);

        NETWORK.clearingMode = FakeNetwork.ClearingMode.ANSWER;
        JsonNode resent = clearingRun();
        JsonNode next = clearingRun();

        List<FakeNetwork.Received> batches = NETWORK.clearingBatches();
        String first = batches.get(0).body().get("batchId").asString();
        assertThat(batches.get(1).body().get("batchId").asString()).isEqualTo(first);
        assertThat(batches.get(1).body().get("records"))
                .isEqualTo(batches.get(0).body().get("records"));
        // The payment captured meanwhile goes in the next batch, not into the resent one.
        assertThat(recordIds(batches.get(1).body().get("records"))).doesNotContain("pay-" + uuid(later));
        assertThat(resent.get(0).get("batchId").asString()).isEqualTo(first);
        assertThat(next.get(0).get("batchId").asString()).isNotEqualTo(first);
        assertThat(payment(id).get("clearing").get("status").asString()).isEqualTo("ACCEPTED");
        assertThat(payment(later).get("clearing").get("status").asString()).isEqualTo("ACCEPTED");
    }

    @Test
    void aRejectedRecordIsKeptForAHumanAndNeverSettles() {
        String id = capture(authorize(500), null);
        NETWORK.rejections.put("pay-" + uuid(id), "REVERSED");

        clearingRun();

        JsonNode clearing = payment(id).get("clearing");
        assertThat(clearing.get("status").asString()).isEqualTo("REJECTED");
        assertThat(clearing.get("rejectionReason").asString()).isEqualTo("REVERSED");
        NETWORK.settleAll();
        poll();
        assertThat(payment(id).get("status").asString()).isEqualTo("CAPTURED");
    }

    @Test
    void aRefusedBatchReturnsItsPaymentsToANewBatch() {
        String id = capture(authorize(400), null);
        NETWORK.clearingMode = FakeNetwork.ClearingMode.REFUSE_401;

        assertThat(clearingRun().get(0).get("status").asString()).isEqualTo("FAILED");
        assertThat(payment(id).has("clearing")).isFalse();

        NETWORK.clearingMode = FakeNetwork.ClearingMode.ANSWER;
        clearingRun();

        List<FakeNetwork.Received> batches = NETWORK.clearingBatches();
        assertThat(batches.getLast().body().get("batchId").asString())
                .isNotEqualTo(batches.getFirst().body().get("batchId").asString());
        assertThat(payment(id).get("clearing").get("status").asString()).isEqualTo("ACCEPTED");
    }

    @Test
    void aBatchRefusedForItsContentIsHeldForAHuman() {
        String id = capture(authorize(450), null);
        NETWORK.clearingMode = FakeNetwork.ClearingMode.REFUSE_422;

        assertThat(clearingRun().get(0).get("status").asString()).isEqualTo("FAILED");

        // Not sent again: it would be refused again and hold back every later payment.
        JsonNode clearing = payment(id).get("clearing");
        assertThat(clearing.get("status").asString()).isEqualTo("REJECTED");
        assertThat(clearing.get("rejectionReason").asString()).isEqualTo("BATCH_REFUSED_422");
    }

    @Test
    void aLostAnswerIsHealedByTheSettlementReport() {
        String id = capture(authorize(650), null);
        NETWORK.clearingMode = FakeNetwork.ClearingMode.LOST_ANSWER;
        clearingRun();
        assertThat(payment(id).get("clearing").get("status").asString()).isEqualTo("SUBMITTED");

        // The network accepted it and settles it before the batch is sent again.
        String report = NETWORK.settleAll();
        poll();

        JsonNode settled = payment(id);
        assertThat(settled.get("status").asString()).isEqualTo("SETTLED");
        assertThat(settled.get("clearing").get("status").asString()).isEqualTo("ACCEPTED");
        assertThat(reconciliation(report)).isEqualTo("MATCHED");
        NETWORK.clearingMode = FakeNetwork.ClearingMode.ANSWER;
        assertThat(clearingRun().get(0).get("status").asString()).isEqualTo("ANSWERED");
        assertThat(payment(id).get("status").asString()).isEqualTo("SETTLED");
    }

    @Test
    void aRecordAcceptedBeforeIsTakenAsAccepted() {
        String id = capture(authorize(300), null);
        clearingRun();
        String clearingId = payment(id).get("clearing").get("clearingId").asString();
        // As if the answer had been lost and the run failed: the payment is sent in a new batch.
        jdbc.update(
                "UPDATE payments SET clearing_status = NULL, clearing_run_id = NULL, clearing_id = NULL WHERE id = ?",
                uuid(id));

        clearingRun();

        assertThat(payment(id).get("clearing").get("clearingId").asString()).isEqualTo(clearingId);
    }

    @Test
    void concurrentRunsPresentEachPaymentOnce() {
        for (int i = 0; i < 5; i++) {
            capture(authorize(100 + i), null);
        }

        CompletableFuture<JsonNode> one = CompletableFuture.supplyAsync(this::clearingRun);
        CompletableFuture<JsonNode> two = CompletableFuture.supplyAsync(this::clearingRun);
        one.join();
        two.join();

        // A record can be sent twice only inside the same batch (a resend), never in two batches.
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM payments WHERE merchant_id = ? AND clearing_status = 'ACCEPTED'",
                        Long.class,
                        merchantId))
                .isEqualTo(5);
        List<String> batchesPerRecord = NETWORK.clearingBatches().stream()
                .flatMap(b -> recordIds(b.body().get("records")).stream()
                        .map(r -> r + "@" + b.body().get("batchId").asString()))
                .distinct()
                .toList();
        assertThat(batchesPerRecord.stream().map(s -> s.substring(0, s.indexOf('@'))))
                .doesNotHaveDuplicates();
    }

    @Test
    void aReportIsBookedOnceHoweverOftenItIsRead() {
        capture(authorize(1_200), null);
        clearingRun();
        String report = NETWORK.settleAll();

        CompletableFuture<JsonNode> one = CompletableFuture.supplyAsync(this::poll);
        CompletableFuture<JsonNode> two = CompletableFuture.supplyAsync(this::poll);
        String booked = one.join().toString() + two.join().toString();

        assertThat(booked.split(report, -1)).hasSize(2); // named once across both polls
        assertThat(poll()).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payouts WHERE report_id = ?", Long.class, report))
                .isEqualTo(1);
    }

    @Test
    void aLineWeCannotPayGoesToSuspense() {
        FakeNetwork.Accepted stranger =
                new FakeNetwork.Accepted(id("clr"), "pay-" + UUID.randomUUID(), "pay-x", 700, "EUR");
        long suspense = balance("SUSPENSE_EUR");

        String report = NETWORK.report(List.of(stranger), 0);
        poll();

        assertThat(balance("SUSPENSE_EUR")).isEqualTo(suspense + 700);
        assertThat(reconciliation(report)).isEqualTo("MISMATCHED");
        assertThat(differences(report)).contains("UNKNOWN_PAYMENT");
    }

    @Test
    void aClearingSettledTwiceIsPaidOnce() {
        String id = capture(authorize(2_000), null);
        clearingRun();
        NETWORK.settleAll();
        poll();
        FakeNetwork.Accepted again = NETWORK.accepted.stream()
                .filter(a -> a.recordId().equals("pay-" + uuid(id)))
                .findFirst()
                .orElseThrow();

        String second = NETWORK.report(List.of(again), 0);
        poll();

        assertThat(differences(second)).contains("ALREADY_SETTLED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payouts WHERE merchant_id = ?", Long.class, merchantId))
                .isEqualTo(1);
    }

    @Test
    void aReportThatDoesNotAddUpIsNotBooked() {
        String id = capture(authorize(900), null);
        clearingRun();
        FakeNetwork.Accepted record = NETWORK.accepted.stream()
                .filter(a -> a.recordId().equals("pay-" + uuid(id)))
                .findFirst()
                .orElseThrow();

        String broken = NETWORK.report(List.of(record), 1);
        poll();

        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM settlement_reports WHERE report_id = ?", Long.class, broken))
                .isZero();
        assertThat(jdbc.queryForObject(
                        "SELECT reason FROM rejected_settlement_reports WHERE report_id = ?", String.class, broken))
                .isEqualTo("DOES_NOT_ADD_UP");
        assertThat(payment(id).get("status").asString()).isEqualTo("CAPTURED");

        // The network sends a corrected report; the rejected one doesn't stand in its way.
        String corrected = NETWORK.report(List.of(record), 0);
        poll();
        assertThat(reconciliation(corrected)).isEqualTo("MATCHED");
        assertThat(payment(id).get("status").asString()).isEqualTo("SETTLED");
    }

    @Test
    void anotherMerchantsPayoutIsNotFound() {
        assertThat(api.get("/v1/payouts/" + PublicId.encode(PublicId.PAYOUT, UUID.randomUUID()))
                        .bearer(key)
                        .send()
                        .statusCode())
                .isEqualTo(404);
    }

    // --- Refunds (ADR 0033).

    @Test
    void aRefundIsClearedAfterItsPaymentSettledAndDeductedFromThePayout() {
        String sale = capture(authorize(1_000), null);
        clearingRun();
        NETWORK.settleAll();
        poll();

        HttpResponse<String> created = refund(sale, 400L, UUID.randomUUID().toString());

        assertThat(created.statusCode()).isEqualTo(201);
        JsonNode refund = ApiClient.json(created);
        assertThat(refund.get("status").asString()).isEqualTo("PENDING");
        assertThat(refund.get("paymentId").asString()).isEqualTo(sale);
        assertThat(payment(sale).get("refundedAmount").get("amountMinor").asLong())
                .isEqualTo(400);

        String next = capture(authorize(2_000), null);
        clearingRun();
        JsonNode record = recordWithId("ref-" + refundUuid(refund));
        assertThat(record.get("type").asString()).isEqualTo("REFUND");
        assertThat(record.get("originalMessageId").asString()).isEqualTo("pay-" + uuid(sale));
        assertThat(record.get("amount").get("amountMinor").asLong()).isEqualTo(400);

        String report = NETWORK.settleAll();
        poll();

        assertThat(reconciliation(report)).isEqualTo("MATCHED");
        JsonNode settled = refundById(refund.get("id").asString());
        assertThat(settled.get("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(settled.get("settledAt")).isNotNull();
        assertThat(payment(next).get("status").asString()).isEqualTo("SETTLED");
        JsonNode payouts =
                ApiClient.json(api.get("/v1/payouts").bearer(key).send()).get("data");
        assertThat(payouts).hasSize(2);
        // 2000 less 1.40% (28), less the 400 given back: no charge on a refund, none returned.
        JsonNode latest = payouts.get(0);
        assertThat(latest.get("amount").get("amountMinor").asLong()).isEqualTo(1_972 - 400);
        assertThat(latest.has("carriedOver")).isFalse();
        assertThat(latest.get("paymentCount").asInt()).isEqualTo(1); // sales only
        JsonNode detail =
                ApiClient.json(api.get("/v1/payouts/" + latest.get("id").asString())
                        .bearer(key)
                        .send());
        assertThat(detail.get("payments")).hasSize(1);
        JsonNode refundLine = detail.get("refunds").get(0);
        assertThat(refundLine.get("refundId").asString())
                .isEqualTo(refund.get("id").asString());
        assertThat(refundLine.get("paymentId").asString()).isEqualTo(sale);
        assertThat(refundLine.get("amount").get("amountMinor").asLong()).isEqualTo(400);

        // Each step was recorded for webhooks (ADR 0034), with the resource as the API shows it.
        List<String> types = new java.util.ArrayList<>();
        ApiClient.json(api.get("/v1/events?limit=100").bearer(key).send())
                .get("data")
                .forEach(e -> types.add(e.get("type").asString()));
        assertThat(types)
                .contains("refund.created", "refund.succeeded", "payment.settled", "payout.paid")
                .doesNotContain("refund.failed");
    }

    @Test
    void aRefundWaitsForItsPaymentToBeAcceptedInClearing() {
        String sale = capture(authorize(900), null);
        String refundId = ApiClient.json(refund(sale, null, UUID.randomUUID().toString()))
                .get("id")
                .asString();

        clearingRun();
        assertThat(recordIds(NETWORK.clearingBatches().getLast().body().get("records")))
                .contains("pay-" + uuid(sale))
                .doesNotContain("ref-" + refundUuid(refundId));

        clearingRun();
        assertThat(recordIds(NETWORK.clearingBatches().getLast().body().get("records")))
                .contains("ref-" + refundUuid(refundId));

        NETWORK.settleAll();
        poll();

        assertThat(refundById(refundId).get("status").asString()).isEqualTo("SUCCEEDED");
        // The sale and its full refund settled together: the merchant owes our charge, so no payout.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payouts WHERE merchant_id = ?", Long.class, merchantId))
                .isZero();
    }

    @Test
    void refundsAreIdempotentAndNeverExceedTheCapture() {
        String sale = authorize(1_000);
        String captureKey = UUID.randomUUID().toString();
        assertThat(captureCall(sale, captureKey, 800).statusCode()).isEqualTo(200);

        String key1 = UUID.randomUUID().toString();
        JsonNode first = ApiClient.json(refund(sale, 300L, key1));
        HttpResponse<String> replay = refund(sale, 300L, key1);
        assertThat(replay.statusCode()).isEqualTo(201);
        assertThat(replay.headers().firstValue("Idempotent-Replayed")).hasValue("true");
        assertThat(ApiClient.json(replay).get("id").asString())
                .isEqualTo(first.get("id").asString());
        assertThat(problem(refund(sale, 400L, key1))).isEqualTo("422 IDEMPOTENCY_KEY_REUSED");
        // A key is unique across the payment operations, both ways.
        assertThat(problem(refund(sale, 100L, captureKey))).isEqualTo("422 IDEMPOTENCY_KEY_REUSED");
        assertThat(problem(captureCall(authorize(500), key1, 500))).isEqualTo("422 IDEMPOTENCY_KEY_REUSED");

        assertThat(problem(refund(sale, 501L, UUID.randomUUID().toString()))).isEqualTo("422 REFUND_EXCEEDS_CAPTURE");
        JsonNode rest = ApiClient.json(refund(sale, null, UUID.randomUUID().toString()));
        assertThat(rest.get("amount").get("amountMinor").asLong()).isEqualTo(500);
        assertThat(problem(refund(sale, 1L, UUID.randomUUID().toString()))).isEqualTo("422 REFUND_EXCEEDS_CAPTURE");
        assertThat(problem(refund(sale, null, UUID.randomUUID().toString()))).isEqualTo("422 REFUND_EXCEEDS_CAPTURE");

        JsonNode list = ApiClient.json(
                        api.get("/v1/payments/" + sale + "/refunds").bearer(key).send())
                .get("data");
        assertThat(list).hasSize(2);
        assertThat(list.get(0).get("id").asString()).isEqualTo(first.get("id").asString());
        assertThat(payment(sale).get("refundedAmount").get("amountMinor").asLong())
                .isEqualTo(800);
    }

    @Test
    void concurrentRefundsNeverExceedTheCapture() {
        String sale = capture(authorize(1_000), null);

        List<CompletableFuture<HttpResponse<String>>> calls = new java.util.ArrayList<>();
        for (int i = 0; i < 8; i++) {
            calls.add(CompletableFuture.supplyAsync(
                    () -> refund(sale, null, UUID.randomUUID().toString())));
        }
        List<Integer> statuses = calls.stream().map(c -> c.join().statusCode()).toList();

        assertThat(statuses).containsOnly(201, 422);
        assertThat(statuses.stream().filter(s -> s == 201)).hasSize(1);
        assertThat(payment(sale).get("refundedAmount").get("amountMinor").asLong())
                .isEqualTo(1_000);
    }

    @Test
    void aRefundInABatchRefusedForItsContentIsHeldNotFailed() {
        String sale = capture(authorize(1_100), null);
        clearingRun();
        String refundId = ApiClient.json(refund(sale, null, UUID.randomUUID().toString()))
                .get("id")
                .asString();
        NETWORK.clearingMode = FakeNetwork.ClearingMode.REFUSE_422;

        clearingRun();

        // The network may have acted on it: it stays PENDING, its amount still reserved, for a human.
        assertThat(refundById(refundId).get("status").asString()).isEqualTo("PENDING");
        assertThat(problem(refund(sale, 1L, UUID.randomUUID().toString()))).isEqualTo("422 REFUND_EXCEEDS_CAPTURE");
        NETWORK.reset();
        clearingRun();
        assertThat(NETWORK.clearingBatches())
                .allSatisfy(b ->
                        assertThat(recordIds(b.body().get("records"))).doesNotContain("ref-" + refundUuid(refundId)));
    }

    @Test
    void refundsOfASaleTheNetworkRejectsFailUnsent() {
        String sale = capture(authorize(1_300), null);
        JsonNode refund = ApiClient.json(refund(sale, 300L, UUID.randomUUID().toString()));
        NETWORK.rejections.put("pay-" + uuid(sale), "REVERSED");

        clearingRun();

        JsonNode failed = refundById(refund.get("id").asString());
        assertThat(failed.get("status").asString()).isEqualTo("FAILED");
        assertThat(failed.get("failureReason").asString()).isEqualTo("SALE_NOT_CLEARED");
        assertThat(payment(sale).get("refundedAmount").get("amountMinor").asLong())
                .isZero();
        clearingRun();
        assertThat(NETWORK.clearingBatches())
                .allSatisfy(b ->
                        assertThat(recordIds(b.body().get("records"))).doesNotContain("ref-" + refundUuid(refund)));
    }

    @Test
    void onlyACapturedPaymentCanBeRefunded() {
        String authorized = authorize(700);
        assertThat(problem(refund(authorized, null, UUID.randomUUID().toString())))
                .isEqualTo("409 PAYMENT_NOT_REFUNDABLE");
        assertThat(problem(refund(
                        PublicId.encode(PublicId.PAYMENT, UUID.randomUUID()),
                        null,
                        UUID.randomUUID().toString())))
                .isEqualTo("404 NOT_FOUND");
        assertThat(problem(api.post("/v1/payments/" + capture(authorize(700), null) + "/refunds")
                        .bearer(key)
                        .idempotencyKey(UUID.randomUUID().toString())
                        .body("{\"amount\": {\"amountMinor\": 100, \"currency\": \"USD\"}}")
                        .send()))
                .isEqualTo("400 VALIDATION_FAILED");
    }

    @Test
    void aRejectedRefundFailsAndFreesTheAmount() {
        String sale = capture(authorize(1_200), null);
        clearingRun();
        JsonNode refund = ApiClient.json(refund(sale, null, UUID.randomUUID().toString()));
        NETWORK.rejections.put("ref-" + refundUuid(refund), "REFUND_EXCEEDS_CLEARED");

        clearingRun();

        JsonNode failed = refundById(refund.get("id").asString());
        assertThat(failed.get("status").asString()).isEqualTo("FAILED");
        assertThat(failed.get("failureReason").asString()).isEqualTo("REFUND_EXCEEDS_CLEARED");
        assertThat(payment(sale).get("refundedAmount").get("amountMinor").asLong())
                .isZero();
        assertThat(refund(sale, 1_200L, UUID.randomUUID().toString()).statusCode())
                .isEqualTo(201);
    }

    @Test
    void refundsOutweighingSalesAreCarriedToTheNextPayout() {
        String sale = capture(authorize(1_000), null);
        clearingRun();
        NETWORK.settleAll();
        poll();
        refund(sale, null, UUID.randomUUID().toString());
        clearingRun();

        String refundReport = NETWORK.settleAll();
        poll();

        assertThat(reconciliation(refundReport)).isEqualTo("MATCHED");
        assertThat(jdbc.queryForObject(
                        "SELECT direction FROM settlement_reports WHERE report_id = ?", String.class, refundReport))
                .isEqualTo("PAY");
        JsonNode payouts =
                ApiClient.json(api.get("/v1/payouts").bearer(key).send()).get("data");
        assertThat(payouts).hasSize(1);

        capture(authorize(3_000), null);
        clearingRun();
        NETWORK.settleAll();
        poll();

        payouts = ApiClient.json(api.get("/v1/payouts").bearer(key).send()).get("data");
        assertThat(payouts).hasSize(2);
        // 3000 less 42, less the 1000 the refund left owing.
        assertThat(payouts.get(0).get("amount").get("amountMinor").asLong()).isEqualTo(2_958 - 1_000);
        assertThat(payouts.get(0).get("carriedOver").get("amountMinor").asLong())
                .isEqualTo(1_000);
    }

    // --- Helpers.

    private HttpResponse<String> refund(String paymentId, Long amountMinor, String idempotencyKey) {
        ApiClient.Call call =
                api.post("/v1/payments/" + paymentId + "/refunds").bearer(key).idempotencyKey(idempotencyKey);
        if (amountMinor != null) {
            call.body("{\"amount\": {\"amountMinor\": %d, \"currency\": \"EUR\"}}".formatted(amountMinor));
        }
        return call.send();
    }

    private JsonNode refundById(String id) {
        return ApiClient.json(api.get("/v1/refunds/" + id).bearer(key).send());
    }

    private static String problem(HttpResponse<String> response) {
        return response.statusCode() + " "
                + ApiClient.json(response).get("code").asString();
    }

    private static UUID refundUuid(JsonNode refund) {
        return refundUuid(refund.get("id").asString());
    }

    private static UUID refundUuid(String refundId) {
        return PublicId.decode(PublicId.REFUND, refundId).orElseThrow();
    }

    private JsonNode recordWithId(String recordId) {
        for (FakeNetwork.Received batch : NETWORK.clearingBatches()) {
            for (JsonNode record : batch.body().get("records")) {
                if (record.get("recordId").asString().equals(recordId)) {
                    return record;
                }
            }
        }
        throw new AssertionError("No clearing record " + recordId);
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

    private String capture(String id, Long amountMinor) {
        HttpResponse<String> response = amountMinor == null
                ? api.post("/v1/payments/" + id + "/capture")
                        .bearer(key)
                        .idempotencyKey(UUID.randomUUID().toString())
                        .send()
                : captureCall(id, UUID.randomUUID().toString(), amountMinor);
        assertThat(response.statusCode()).isEqualTo(200);
        return id;
    }

    private HttpResponse<String> captureCall(String id, String idempotencyKey, long amountMinor) {
        return api.post("/v1/payments/" + id + "/capture")
                .bearer(key)
                .idempotencyKey(idempotencyKey)
                .body("{\"amount\": {\"amountMinor\": %d, \"currency\": \"EUR\"}}".formatted(amountMinor))
                .send();
    }

    private JsonNode clearingRun() {
        HttpResponse<String> response =
                api.post("/admin/v1/clearing-runs").bearer(OPERATOR_KEY).send();
        assertThat(response.statusCode()).isEqualTo(200);
        return ApiClient.json(response).get("data");
    }

    private JsonNode poll() {
        HttpResponse<String> response =
                api.post("/admin/v1/settlement-polls").bearer(OPERATOR_KEY).send();
        assertThat(response.statusCode()).isEqualTo(200);
        return ApiClient.json(response).get("data");
    }

    private JsonNode payment(String id) {
        return ApiClient.json(api.get("/v1/payments/" + id).bearer(key).send());
    }

    private JsonNode recordFor(String paymentId) {
        String recordId = "pay-" + uuid(paymentId);
        for (FakeNetwork.Received batch : NETWORK.clearingBatches()) {
            for (JsonNode record : batch.body().get("records")) {
                if (record.get("recordId").asString().equals(recordId)) {
                    return record;
                }
            }
        }
        throw new AssertionError("No clearing record for " + paymentId);
    }

    private static List<String> recordIds(JsonNode records) {
        List<String> ids = new java.util.ArrayList<>();
        records.forEach(r -> ids.add(r.get("recordId").asString()));
        return ids;
    }

    private static UUID uuid(String paymentId) {
        return PublicId.decode(PublicId.PAYMENT, paymentId).orElseThrow();
    }

    private static String id(String prefix) {
        return PublicId.encode(prefix, UUID.randomUUID());
    }

    private long balance(String internalCode) {
        return jdbc.queryForObject("""
                SELECT coalesce(sum(e.amount_minor), 0) FROM ledger_accounts a
                LEFT JOIN ledger_entries e ON e.account_id = a.id WHERE a.internal_code = ?
                """, Long.class, internalCode);
    }

    private String reconciliation(String reportId) {
        return jdbc.queryForObject(
                "SELECT reconciliation FROM settlement_reports WHERE report_id = ?", String.class, reportId);
    }

    private String differences(String reportId) {
        return jdbc.queryForObject(
                "SELECT differences::text FROM settlement_reports WHERE report_id = ?", String.class, reportId);
    }
}
