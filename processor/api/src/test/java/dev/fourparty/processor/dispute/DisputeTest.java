package dev.fourparty.processor.dispute;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.processor.ApiClient;
import dev.fourparty.processor.IntegrationTest;
import dev.fourparty.processor.payment.FakeNetwork;
import dev.fourparty.processor.payment.NetworkClient;
import dev.fourparty.processor.web.PublicId;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.UUID;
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
 * Disputes end to end (PR7 design): polled from a network over real HTTP ({@link FakeNetwork}, requests
 * checked against acquirer.yaml), answered by the merchant (responses checked against payments.yaml),
 * and settled as lines of the network's reports. Every test ends with the ledger's invariants.
 */
@IntegrationTest
class DisputeTest {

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

    @Autowired
    DisputeService disputes;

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
        NETWORK.reset();
        settle();
        assertThat(jdbc.queryForObject("SELECT coalesce(sum(amount_minor), 0) FROM ledger_entries", Long.class))
                .isZero();
        // Each dispute step is paid at most once, for exactly the dispute's amount, signed by the step.
        assertThat(jdbc.queryForList("""
                SELECT l.dispute_id FROM settlement_lines l JOIN disputes d ON d.id = l.dispute_id
                WHERE l.amount_minor <> CASE l.type WHEN 'REPRESENTMENT' THEN d.amount_minor ELSE -d.amount_minor END
                """, UUID.class)).isEmpty();
        // What disputes hold of each payment is what its disputes not won by the merchant add up to.
        assertThat(jdbc.queryForList("""
                SELECT p.id FROM payments p
                WHERE p.disputed_amount_minor <> (SELECT coalesce(sum(d.amount_minor), 0) FROM disputes d
                    WHERE d.payment_id = p.id AND d.outcome IS DISTINCT FROM 'ACQUIRER_WON')
                """, UUID.class)).isEmpty();
        // Merchants are paid everything they are owed; disputes may leave them owing.
        assertThat(jdbc.queryForList("""
                SELECT a.id FROM ledger_accounts a JOIN ledger_entries e ON e.account_id = a.id
                WHERE a.kind = 'MERCHANT' GROUP BY a.id HAVING sum(e.amount_minor) > 0
                """, UUID.class)).isEmpty();
    }

    @Test
    void aChargebackIsTakenFromTheMerchantAndARepresentmentGivesItBack() {
        String payment = settledPayment(2_000);
        String networkId = NETWORK.fileDispute("pay-" + uuid(payment), 2_000);

        assertThat(disputes.poll()).isGreaterThanOrEqualTo(1);

        JsonNode list =
                ApiClient.json(api.get("/v1/disputes").bearer(key).send()).get("data");
        assertThat(list).hasSize(1);
        JsonNode dispute = list.get(0);
        String id = dispute.get("id").asString();
        assertThat(dispute.get("status").asString()).isEqualTo("OPEN");
        assertThat(dispute.get("paymentId").asString()).isEqualTo(payment);
        assertThat(dispute.get("respondBy")).isNotNull();
        assertThat(dispute.get("reasonCode").asString()).isEqualTo("NOT_RECEIVED");
        assertThat(payment(payment).get("disputedAmount").get("amountMinor").asLong())
                .isEqualTo(2_000);
        HttpResponse<String> refund = api.post("/v1/payments/" + payment + "/refunds")
                .bearer(key)
                .idempotencyKey(UUID.randomUUID().toString())
                .send();
        assertThat(refund.statusCode()).isEqualTo(422);
        assertThat(ApiClient.json(refund).get("code").asString()).isEqualTo("REFUND_EXCEEDS_CAPTURE");
        assertThat(eventTypes()).contains("dispute.created");

        String chargeback = NETWORK.settleAll();
        settle();
        assertThat(reconciliation(chargeback)).isEqualTo("MATCHED");
        assertThat(merchantBalance()).isEqualTo(-2_000);

        HttpResponse<String> represented = represent(id, "Signed delivery note");
        assertThat(represented.statusCode()).isEqualTo(200);
        assertThat(ApiClient.json(represented).get("status").asString()).isEqualTo("REPRESENTED");
        assertThat(ApiClient.json(represented).has("respondBy")).isFalse(); // the issuer's turn now
        assertThat(represent(id, "Signed delivery note").statusCode()).isEqualTo(200); // a retry
        HttpResponse<String> other = represent(id, "Something else");
        assertThat(other.statusCode()).isEqualTo(409);
        assertThat(ApiClient.json(other).get("code").asString()).isEqualTo("INVALID_TRANSITION");
        assertThat(NETWORK.disputeAnswers()).hasSize(3);

        String representment = NETWORK.settleAll();
        settle();
        assertThat(reconciliation(representment)).isEqualTo("MATCHED");
        assertThat(merchantBalance()).isZero();

        NETWORK.issuerAccepts(networkId);
        disputes.poll();
        JsonNode closed = dispute(id);
        assertThat(closed.get("status").asString()).isEqualTo("CLOSED");
        assertThat(closed.get("outcome").asString()).isEqualTo("WON");
        assertThat(closed.get("closedReason").asString()).isEqualTo("ISSUER_ACCEPTED");
        assertThat(payment(payment).has("disputedAmount")).isFalse();
        assertThat(eventTypes()).contains("dispute.updated", "dispute.closed");
    }

    @Test
    void acceptingLosesAndAnArbitrationForTheIssuerTakesTheMoneyAgain() {
        String first = settledPayment(1_000);
        String second = settledPayment(3_000);
        NETWORK.fileDispute("pay-" + uuid(first), 1_000);
        String escalated = NETWORK.fileDispute("pay-" + uuid(second), 3_000);
        disputes.poll();
        String firstId = disputeOf(first);
        String secondId = disputeOf(second);

        HttpResponse<String> accepted = api.post("/v1/disputes/" + firstId + "/acceptance")
                .bearer(key)
                .idempotencyKey(UUID.randomUUID().toString())
                .send();
        assertThat(accepted.statusCode()).isEqualTo(200);
        assertThat(ApiClient.json(accepted).get("outcome").asString()).isEqualTo("LOST");
        assertThat(represent(firstId, "Too late").statusCode()).isEqualTo(409);

        assertThat(represent(secondId, "Receipt").statusCode()).isEqualTo(200);
        NETWORK.escalate(escalated);
        disputes.poll();
        assertThat(dispute(secondId).get("status").asString()).isEqualTo("ARBITRATION");
        NETWORK.rule(escalated, true);
        disputes.poll();
        assertThat(dispute(secondId).get("outcome").asString()).isEqualTo("LOST");

        String report = NETWORK.settleAll();
        settle();
        assertThat(reconciliation(report)).isEqualTo("MATCHED");
        // Chargebacks of 1,000 and 3,000, the representment back, the arbitration taken again.
        assertThat(merchantBalance()).isEqualTo(-4_000);
        JsonNode payout = lastPayoutWithDisputes();
        assertThat(payout).isNull(); // nothing to pay: the merchant owes
    }

    @Test
    void aMerchantIsPaidItsSalesLessItsChargebacksInOnePayout() {
        String disputed = settledPayment(1_000);
        NETWORK.fileDispute("pay-" + uuid(disputed), 400);
        disputes.poll();
        String sale = capture(authorize(5_000));
        clearingRun();

        NETWORK.settleAll();
        settle();

        JsonNode payouts =
                ApiClient.json(api.get("/v1/payouts").bearer(key).send()).get("data");
        JsonNode payout =
                ApiClient.json(api.get("/v1/payouts/" + payouts.get(0).get("id").asString())
                        .bearer(key)
                        .send());
        // 5,000 less our 1.40% (70), less the 400 chargeback.
        assertThat(payout.get("amount").get("amountMinor").asLong()).isEqualTo(4_930 - 400);
        assertThat(payout.get("disputes")).hasSize(1);
        assertThat(payout.get("disputes").get(0).get("type").asString()).isEqualTo("CHARGEBACK");
        assertThat(payout.get("disputes")
                        .get(0)
                        .get("amount")
                        .get("amountMinor")
                        .asLong())
                .isEqualTo(-400);
        assertThat(payout.get("payments").toString()).contains(sale);
        // Only what the dispute holds is kept from refunds.
        assertThat(api.post("/v1/payments/" + disputed + "/refunds")
                        .bearer(key)
                        .idempotencyKey(UUID.randomUUID().toString())
                        .body("{\"amount\": {\"amountMinor\": 600, \"currency\": \"EUR\"}}")
                        .send()
                        .statusCode())
                .isEqualTo(201);
    }

    @Test
    void anOlderStateOrTheSameChangeAgainIsIgnored() {
        String payment = settledPayment(800);
        String networkId = NETWORK.fileDispute("pay-" + uuid(payment), 800);
        disputes.poll();
        JsonNode open = NETWORK.dispute(networkId);
        String id = disputeOf(payment);
        represent(id, "Receipt");
        long events =
                eventTypes().stream().filter(t -> t.startsWith("dispute.")).count();

        // The change the poll finds is the one the answer already applied; then an older one arrives.
        disputes.poll();
        assertThat(disputes.apply(networkDispute(open), Instant.now())).isFalse();

        assertThat(dispute(id).get("status").asString()).isEqualTo("REPRESENTED");
        assertThat(eventTypes().stream().filter(t -> t.startsWith("dispute.")).count())
                .isEqualTo(events);
        assertThat(payment(payment).get("disputedAmount").get("amountMinor").asLong())
                .isEqualTo(800);
    }

    @Test
    void aNetworkThatDoesNotAnswerIsA503AndChangesNothing() {
        String payment = settledPayment(900);
        NETWORK.fileDispute("pay-" + uuid(payment), 900);
        disputes.poll();
        String id = disputeOf(payment);
        NETWORK.disputeMode = FakeNetwork.DisputeMode.DOWN;

        HttpResponse<String> down = represent(id, "Receipt");

        assertThat(down.statusCode()).isEqualTo(503);
        assertThat(ApiClient.json(down).get("code").asString()).isEqualTo("NETWORK_UNAVAILABLE");
        assertThat(disputes.poll()).isZero();
        assertThat(dispute(id).get("status").asString()).isEqualTo("OPEN");
        NETWORK.disputeMode = FakeNetwork.DisputeMode.ANSWER;
        assertThat(represent(id, "Receipt").statusCode()).isEqualTo(200);
    }

    @Test
    void aStrayNotFoundIsNotARefusal() {
        String payment = settledPayment(600);
        NETWORK.fileDispute("pay-" + uuid(payment), 600);
        disputes.poll();
        NETWORK.disputeMode = FakeNetwork.DisputeMode.MISROUTED;

        HttpResponse<String> misrouted = represent(disputeOf(payment), "Receipt");

        // Not "the dispute moved on": the merchant must try again before its deadline.
        assertThat(misrouted.statusCode()).isEqualTo(503);
        assertThat(ApiClient.json(misrouted).get("code").asString()).isEqualTo("NETWORK_UNAVAILABLE");
    }

    @Test
    void aRepresentmentOfAChargebackTheMerchantNeverPaidGoesToSuspense() {
        String payment = settledPayment(1_500);
        NETWORK.fileDispute("pay-" + uuid(payment), 1_500);
        long suspense = balance("SUSPENSE_EUR");

        // The network doesn't list disputes while the chargeback settles: its line goes to SUSPENSE.
        NETWORK.disputeMode = FakeNetwork.DisputeMode.DOWN;
        String chargeback = NETWORK.settleAll();
        settle();
        assertThat(differences(chargeback)).contains("UNKNOWN_DISPUTE");
        assertThat(merchantBalance()).isZero();

        NETWORK.disputeMode = FakeNetwork.DisputeMode.ANSWER;
        disputes.poll();
        assertThat(represent(disputeOf(payment), "Receipt").statusCode()).isEqualTo(200);
        String representment = NETWORK.settleAll();
        settle();

        // Never charged, so not given it back: both lines wait in SUSPENSE for a human.
        assertThat(differences(representment)).contains("EARLIER_STEP_UNSETTLED");
        assertThat(merchantBalance()).isZero();
        assertThat(balance("SUSPENSE_EUR") - suspense).isEqualTo(-1_500 + 1_500);
        assertThat(lastPayoutWithDisputes()).isNull();
    }

    @Test
    void aPayoutOfARepresentmentAloneCountsItsPayment() {
        String disputed = settledPayment(2_000);
        NETWORK.fileDispute("pay-" + uuid(disputed), 2_000);
        disputes.poll();
        capture(authorize(5_000));
        clearingRun();
        NETWORK.settleAll();
        settle(); // 4,930 less the 2,000 chargeback

        assertThat(represent(disputeOf(disputed), "Receipt").statusCode()).isEqualTo(200);
        NETWORK.settleAll();
        settle();

        JsonNode latest = ApiClient.json(api.get("/v1/payouts").bearer(key).send())
                .get("data")
                .get(0);
        assertThat(latest.get("amount").get("amountMinor").asLong()).isEqualTo(2_000);
        assertThat(latest.get("paymentCount").asInt()).isEqualTo(1);
    }

    @Test
    void aDisputeFirstSeenClosedIsAnnouncedClosed() {
        String payment = settledPayment(400);
        String networkId = NETWORK.fileDispute("pay-" + uuid(payment), 400);
        tools.jackson.databind.node.ObjectNode lapsed = (tools.jackson.databind.node.ObjectNode)
                NETWORK.dispute(networkId).deepCopy();
        lapsed.put("status", "CLOSED");
        lapsed.put("outcome", "ISSUER_WON");
        lapsed.put("closedReason", "ACQUIRER_LATE");
        lapsed.put("sequence", lapsed.get("sequence").asLong() + 1);

        assertThat(disputes.apply(networkDispute(lapsed), Instant.now())).isTrue();

        assertThat(eventTypes()).contains("dispute.created", "dispute.closed");
        assertThat(dispute(disputeOf(payment)).get("outcome").asString()).isEqualTo("LOST");
    }

    @Test
    void aDisputeOfNoPaymentOfOursIsKeptForAHumanAndItsLineGoesToSuspense() {
        long suspense = balance("SUSPENSE_EUR");
        NETWORK.fileDispute("pay-" + UUID.randomUUID(), 500);
        disputes.poll();

        assertThat(ApiClient.json(api.get("/v1/disputes").bearer(key).send()).get("data"))
                .isEmpty();
        String report = NETWORK.settleAll();
        settle();

        assertThat(reconciliation(report)).isEqualTo("MISMATCHED");
        assertThat(differences(report)).contains("UNKNOWN_PAYMENT");
        assertThat(balance("SUSPENSE_EUR") - suspense).isEqualTo(-500);
    }

    @Test
    void anotherMerchantsDisputeIsNotFound() {
        String payment = settledPayment(700);
        NETWORK.fileDispute("pay-" + uuid(payment), 700);
        disputes.poll();
        String id = disputeOf(payment);
        setUp(); // another merchant

        assertThat(api.get("/v1/disputes/" + id).bearer(key).send().statusCode())
                .isEqualTo(404);
        assertThat(api.post("/v1/disputes/" + id + "/acceptance")
                        .bearer(key)
                        .idempotencyKey(UUID.randomUUID().toString())
                        .send()
                        .statusCode())
                .isEqualTo(404);
    }

    // --- Helpers.

    private String settledPayment(long amountMinor) {
        String id = capture(authorize(amountMinor));
        clearingRun();
        NETWORK.settleAll();
        settle();
        assertThat(payment(id).get("status").asString()).isEqualTo("SETTLED");
        return id;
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

    private String capture(String id) {
        assertThat(api.post("/v1/payments/" + id + "/capture")
                        .bearer(key)
                        .idempotencyKey(UUID.randomUUID().toString())
                        .send()
                        .statusCode())
                .isEqualTo(200);
        return id;
    }

    private void clearingRun() {
        assertThat(api.post("/admin/v1/clearing-runs")
                        .bearer(OPERATOR_KEY)
                        .send()
                        .statusCode())
                .isEqualTo(200);
    }

    private void settle() {
        assertThat(api.post("/admin/v1/settlement-polls")
                        .bearer(OPERATOR_KEY)
                        .send()
                        .statusCode())
                .isEqualTo(200);
    }

    private HttpResponse<String> represent(String id, String evidence) {
        return api.post("/v1/disputes/" + id + "/representment")
                .bearer(key)
                .idempotencyKey(UUID.randomUUID().toString())
                .body("{\"evidence\": \"%s\"}".formatted(evidence))
                .send();
    }

    private JsonNode dispute(String id) {
        return ApiClient.json(api.get("/v1/disputes/" + id).bearer(key).send());
    }

    private String disputeOf(String payment) {
        for (JsonNode d :
                ApiClient.json(api.get("/v1/disputes").bearer(key).send()).get("data")) {
            if (d.get("paymentId").asString().equals(payment)) {
                return d.get("id").asString();
            }
        }
        throw new AssertionError("No dispute of " + payment);
    }

    private JsonNode payment(String id) {
        return ApiClient.json(api.get("/v1/payments/" + id).bearer(key).send());
    }

    private java.util.List<String> eventTypes() {
        java.util.List<String> types = new java.util.ArrayList<>();
        ApiClient.json(api.get("/v1/events").bearer(key).send())
                .get("data")
                .forEach(e -> types.add(e.get("type").asString()));
        return types;
    }

    private JsonNode lastPayoutWithDisputes() {
        JsonNode payouts =
                ApiClient.json(api.get("/v1/payouts").bearer(key).send()).get("data");
        for (JsonNode p : payouts) {
            JsonNode full = ApiClient.json(
                    api.get("/v1/payouts/" + p.get("id").asString()).bearer(key).send());
            if (full.has("disputes") && !full.get("disputes").isEmpty()) {
                return full;
            }
        }
        return null;
    }

    private long merchantBalance() {
        return jdbc.queryForObject("""
                SELECT coalesce(sum(e.amount_minor), 0) FROM ledger_accounts a
                LEFT JOIN ledger_entries e ON e.account_id = a.id WHERE a.merchant_id = ?
                """, Long.class, merchantId);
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

    private static NetworkClient.NetworkDispute networkDispute(JsonNode d) {
        return dev.fourparty.processor.payment.HttpNetworkClient.dispute(d);
    }

    private static UUID uuid(String paymentId) {
        return PublicId.decode(PublicId.PAYMENT, paymentId).orElseThrow();
    }
}
