package dev.fourparty.neobank.dispute;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.neobank.ApiClient;
import dev.fourparty.neobank.IntegrationTest;
import dev.fourparty.neobank.TestUsers;
import dev.fourparty.neobank.ledger.LedgerInvariants;
import dev.fourparty.neobank.web.PublicId;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.http.HttpResponse;
import java.util.UUID;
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
import tools.jackson.databind.node.ObjectNode;

/**
 * Disputes on the issuer side (N6; ADR 0036): the customer disputes through the public API, the worker
 * files with a {@link FakeNetwork}, and the network's updates arrive on the issuer interface as the real
 * network sends them. Every test ends with the ledger invariants, the dispute ones included.
 */
@IntegrationTest
class DisputeTest {

    static final String NETWORK_KEY = "dev-network-key-change-me";
    static final FakeNetwork NETWORK = start();

    @DynamicPropertySource
    static void network(DynamicPropertyRegistry registry) {
        registry.add("neobank.disputes.network-url", NETWORK::url);
        registry.add("neobank.disputes.network-key", () -> "dev-cais-network-key-change-me");
    }

    private static FakeNetwork start() {
        try {
            return new FakeNetwork();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @AfterAll
    static void stop() {
        NETWORK.close();
    }

    @LocalServerPort
    int port;

    @Autowired
    TestUsers users;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    LedgerInvariants invariants;

    @Autowired
    DisputeService disputes;

    ApiClient api;
    TestUsers.CreatedUser user;
    String accountId;
    String pan;
    int expMonth;
    int expYear;

    @BeforeEach
    void setUp() {
        NETWORK.mode = FakeNetwork.Mode.OK;
        api = new ApiClient(port);
        user = users.active(api);
        accountId = TestUsers.mainAccountId(api, user);
        TestUsers.topUp(api, user, accountId, 10_000, UUID.randomUUID().toString());
        String cardId = ApiClient.json(api.post("/v1/cards")
                        .bearer(user.token())
                        .idempotencyKey(UUID.randomUUID().toString())
                        .body("{\"name\": \"Main\"}")
                        .send())
                .get("id")
                .asString();
        JsonNode details = ApiClient.json(
                api.get("/v1/cards/" + cardId + "/details").bearer(user.token()).send());
        pan = details.get("number").asString();
        expMonth = details.get("expMonth").asInt();
        expYear = details.get("expYear").asInt();
    }

    @AfterEach
    void moneyStillAddsUp() {
        assertThat(invariants.balancesNotMatchingEntries()).isEmpty();
        assertThat(invariants.unbalancedTransactions()).isEmpty();
        assertThat(invariants.negativeCustomerBalances()).isEmpty();
        assertThat(invariants.networkSettlementDifference("EUR")).isZero();
        assertThat(invariants.refundsNotMatchingLedger()).isEmpty();
        assertThat(invariants.disputesNotMatchingLedger()).isEmpty();
    }

    @Test
    void aDisputeIsCreditedOnceTheNetworkHasIt() {
        String payment = pay(2_500);
        String key = UUID.randomUUID().toString();

        HttpResponse<String> created = dispute(payment, null, key);
        assertThat(created.statusCode()).isEqualTo(202);
        JsonNode dispute = ApiClient.json(created);
        String id = dispute.get("id").asString();
        assertThat(dispute.get("status").asString()).isEqualTo("SUBMITTING");
        assertThat(dispute.get("amount").get("amountMinor").asLong()).isEqualTo(2_500);
        assertThat(dispute.get("merchantName").asString()).isEqualTo("Coffee Corner");
        assertThat(balance()).isEqualTo(7_500); // nothing credited before the network has it
        HttpResponse<String> replay = dispute(payment, null, key);
        assertThat(ApiClient.json(replay).get("id").asString()).isEqualTo(id);

        assertThat(disputes.fileOnce()).isEqualTo(1);

        JsonNode open = get(id);
        assertThat(open.get("status").asString()).isEqualTo("OPEN");
        assertThat(open.has("respondBy")).isFalse(); // the merchant's deadline, not the customer's
        assertThat(balance()).isEqualTo(10_000);
        JsonNode chargeback = transactions().get(0);
        assertThat(chargeback.get("type").asString()).isEqualTo("CARD_CHARGEBACK");
        assertThat(chargeback.get("direction").asString()).isEqualTo("CREDIT");
        assertThat(chargeback.get("cardPayment").get("dispute").get("id").asString())
                .isEqualTo(id);
        JsonNode paymentRow = transactions().get(1);
        assertThat(paymentRow.get("cardPayment").get("dispute").get("status").asString())
                .isEqualTo("OPEN");
        // Filed with our id and our network key; filing again changes nothing.
        ObjectNode atNetwork = NETWORK.byIssuerDisputeId(id);
        assertThat(atNetwork.get("originalMessageId").asString()).startsWith("nw-");
        assertThat(NETWORK.authorizations).contains("Bearer dev-cais-network-key-change-me");
        assertThat(disputes.fileOnce()).isZero();
        assertThat(ApiClient.json(api.get("/v1/disputes").bearer(user.token()).send())
                        .get("data")
                        .get(0)
                        .get("id")
                        .asString())
                .isEqualTo(id);
    }

    @Test
    void aRepresentmentTakesItBackAndArbitrationWonCreditsAgain() {
        String id = openDispute(pay(3_000));
        String networkId = NETWORK.byIssuerDisputeId(id).get("id").asString();

        JsonNode represented = NETWORK.represent(networkId, "Delivered, signed for");
        update("REPRESENTED", represented);
        update("REPRESENTED", represented); // delivered twice

        JsonNode mine = get(id);
        assertThat(mine.get("status").asString()).isEqualTo("REPRESENTED");
        assertThat(mine.get("merchantEvidence").asString()).isEqualTo("Delivered, signed for");
        assertThat(mine.has("respondBy")).isTrue();
        assertThat(balance()).isEqualTo(7_000);
        assertThat(transactions().get(0).get("type").asString()).isEqualTo("CARD_REPRESENTMENT");

        JsonNode escalated = ApiClient.json(step(id, "escalation", 200));
        assertThat(escalated.get("status").asString()).isEqualTo("ARBITRATION");
        step(id, "escalation", 200); // repeat
        assertThat(ApiClient.json(step(id, "acceptance", 409)).get("code").asString())
                .isEqualTo("INVALID_TRANSITION");

        ObjectNode ruled = NETWORK.disputes.get(networkId);
        FakeNetwork.close(ruled, "ISSUER_WON", "ARBITRATION");
        update("CLOSED", ruled);

        JsonNode won = get(id);
        assertThat(won.get("outcome").asString()).isEqualTo("WON");
        assertThat(balance()).isEqualTo(10_000);

        // The settlement lines of the three steps reconcile by the network's dispute id.
        String report = report(
                disputeLine(networkId, "CHARGEBACK", -3_000),
                disputeLine(networkId, "REPRESENTMENT", 3_000),
                disputeLine(networkId, "ARBITRATION", -3_000));
        assertThat(postReport(report).statusCode()).isEqualTo(200);
        assertThat(reconciliation(report)).isEqualTo("MATCHED");
    }

    @Test
    void acceptingTheMerchantsEvidenceLeavesTheMoneyWithTheMerchant() {
        String id = openDispute(pay(1_500));
        String networkId = NETWORK.byIssuerDisputeId(id).get("id").asString();
        update("REPRESENTED", NETWORK.represent(networkId, "Not as described? It was."));

        JsonNode closed = ApiClient.json(step(id, "acceptance", 200));

        assertThat(closed.get("status").asString()).isEqualTo("CLOSED");
        assertThat(closed.get("outcome").asString()).isEqualTo("LOST");
        assertThat(closed.get("closedReason").asString()).isEqualTo("ISSUER_ACCEPTED");
        assertThat(balance()).isEqualTo(8_500);
        step(id, "acceptance", 200);
    }

    @Test
    void aDisputeTheNetworkRefusesCreditsNothingAndCanBeOpenedAgain() {
        String payment = pay(1_000);
        String id = ApiClient.json(dispute(payment, null, UUID.randomUUID().toString()))
                .get("id")
                .asString();
        NETWORK.mode = FakeNetwork.Mode.REFUSE;

        disputes.fileOnce();

        JsonNode rejected = get(id);
        assertThat(rejected.get("status").asString()).isEqualTo("REJECTED");
        assertThat(rejected.get("rejectionReason").asString()).isEqualTo("NOT_CLEARED");
        assertThat(balance()).isEqualTo(9_000);
        assertThat(transactions().get(0).get("cardPayment").has("dispute")).isFalse();
        NETWORK.mode = FakeNetwork.Mode.OK;
        assertThat(dispute(payment, null, UUID.randomUUID().toString()).statusCode())
                .isEqualTo(202);
    }

    @Test
    void aStrayNotFoundIsRetriedNotTakenAsARefusal() {
        String id = ApiClient.json(dispute(pay(600), null, UUID.randomUUID().toString()))
                .get("id")
                .asString();
        NETWORK.mode = FakeNetwork.Mode.MISROUTED;

        assertThat(disputes.fileOnce()).isZero();

        assertThat(get(id).get("status").asString()).isEqualTo("SUBMITTING");
        NETWORK.mode = FakeNetwork.Mode.OK;
        jdbc.update("UPDATE card_disputes SET next_attempt_at = now() - interval '1 second' WHERE id = ?", uuid(id));
        assertThat(disputes.fileOnce()).isEqualTo(1);
        assertThat(get(id).get("status").asString()).isEqualTo("OPEN");
    }

    @Test
    void aStatusWeDontKnowKeepsOursAndStillMovesTheMoney() {
        String id = ApiClient.json(dispute(pay(1_200), null, UUID.randomUUID().toString()))
                .get("id")
                .asString();
        disputes.fileOnce(); // other tests' disputes due now may be filed too
        assertThat(get(id).get("status").asString()).isEqualTo("OPEN");
        JsonNode represented = NETWORK.represent(filedNetworkId(id), "Receipt");
        ObjectNode later = (ObjectNode) represented.deepCopy();
        later.put("status", "PRE_ARBITRATION");

        update("REPRESENTED", later);

        assertThat(get(id).get("status").asString()).isEqualTo("OPEN");
        assertThat(balance()).isEqualTo(8_800); // credited, then the representment taken back
        update("REPRESENTED", represented);
        assertThat(get(id).get("status").asString()).isEqualTo("REPRESENTED");
        assertThat(balance()).isEqualTo(8_800);
    }

    @Test
    void aNetworkThatDoesNotAnswerIsTriedAgainLater() {
        String id = ApiClient.json(dispute(pay(800), null, UUID.randomUUID().toString()))
                .get("id")
                .asString();
        NETWORK.mode = FakeNetwork.Mode.DOWN;

        assertThat(disputes.fileOnce()).isZero();
        assertThat(get(id).get("status").asString()).isEqualTo("SUBMITTING");
        assertThat(disputes.fileOnce()).isZero(); // backing off: not due yet

        NETWORK.mode = FakeNetwork.Mode.OK;
        jdbc.update("UPDATE card_disputes SET next_attempt_at = now() - interval '1 second' WHERE id = ?", uuid(id));
        assertThat(disputes.fileOnce()).isEqualTo(1);
        assertThat(get(id).get("status").asString()).isEqualTo("OPEN");
        assertThat(balance()).isEqualTo(10_000);
    }

    @Test
    void anUpdateBeforeTheFilingAnswerAndUpdatesOutOfOrderAreAppliedOnce() {
        String id = ApiClient.json(dispute(pay(2_000), null, UUID.randomUUID().toString()))
                .get("id")
                .asString();
        // The network has it (our answer was lost); the merchant represents; then the customer stays silent.
        NETWORK.mode = FakeNetwork.Mode.DOWN;
        disputes.fileOnce();
        NETWORK.mode = FakeNetwork.Mode.OK;
        ObjectNode atNetwork = filedAtNetwork(id);
        JsonNode represented = NETWORK.represent(atNetwork.get("id").asString(), "Receipt");
        ObjectNode closed = (ObjectNode) represented.deepCopy();
        FakeNetwork.close(closed, "ACQUIRER_WON", "ISSUER_LATE");

        update("CLOSED", closed); // arrives first
        update("REPRESENTED", represented);

        JsonNode mine = get(id);
        assertThat(mine.get("status").asString()).isEqualTo("CLOSED");
        assertThat(mine.get("outcome").asString()).isEqualTo("LOST");
        assertThat(balance()).isEqualTo(8_000); // credited, then taken back: once each
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM card_dispute_postings WHERE dispute_id = ?", Long.class, uuid(id)))
                .isEqualTo(2);
    }

    @Test
    void onlyWhatIsLeftOfACompletedPaymentCanBeDisputed() {
        String payment = pay(4_000);
        refund(payment, 1_500);

        HttpResponse<String> tooMuch =
                dispute(payment, 2_501L, UUID.randomUUID().toString());
        assertThat(tooMuch.statusCode()).isEqualTo(422);
        assertThat(ApiClient.json(tooMuch).get("code").asString()).isEqualTo("DISPUTE_EXCEEDS_PAYMENT");
        JsonNode rest = ApiClient.json(dispute(payment, null, UUID.randomUUID().toString()));
        assertThat(rest.get("amount").get("amountMinor").asLong()).isEqualTo(2_500);
        HttpResponse<String> again = dispute(payment, 1L, UUID.randomUUID().toString());
        assertThat(ApiClient.json(again).get("code").asString()).isEqualTo("NOT_DISPUTABLE");

        String pending = transactionOf(authorize(700));
        assertThat(ApiClient.json(dispute(pending, null, UUID.randomUUID().toString()))
                        .get("code")
                        .asString())
                .isEqualTo("NOT_DISPUTABLE");
        TestUsers.CreatedUser stranger = users.active(api);
        assertThat(api.post("/v1/disputes")
                        .bearer(stranger.token())
                        .idempotencyKey(UUID.randomUUID().toString())
                        .body("{\"transactionId\": \"%s\", \"reasonCode\": \"FRAUD\"}".formatted(payment))
                        .send()
                        .statusCode())
                .isEqualTo(404);
        reverseAll(pending);
    }

    @Test
    void aSettlementLineOfAnUnknownTypeIsBookedAndSetAside() {
        String report = report("""
                {"clearingId": "%s", "originalMessageId": "nw-x", "type": "SOMETHING_NEW",
                 "amount": {"amountMinor": -100, "currency": "EUR"}, "interchange": {"amountMinor": 0, "currency": "EUR"},
                 "schemeFee": {"amountMinor": 0, "currency": "EUR"}}
                """.formatted(PublicId.encode("clr", UUID.randomUUID())), -100);

        assertThat(postReport(report).statusCode()).isEqualTo(200);
        assertThat(reconciliation(report)).isEqualTo("MISMATCHED");
        assertThat(jdbc.queryForObject(
                        "SELECT differences::text FROM settlement_reports WHERE report_id = ?",
                        String.class,
                        reportId(report)))
                .contains("UNKNOWN_TYPE");
    }

    @Test
    void anUnknownLineTypeWithADisputeIdIsSetAsideNotRefused() {
        String report = report(
                """
                {"clearingId": "%s", "originalMessageId": "nw-x", "type": "CHARGEBACK_REVERSAL",
                 "disputeId": "%s",
                 "amount": {"amountMinor": 300, "currency": "EUR"}, "interchange": {"amountMinor": 0, "currency": "EUR"},
                 "schemeFee": {"amountMinor": 0, "currency": "EUR"}}
                """.formatted(PublicId.encode("clr", UUID.randomUUID()), PublicId.encode("dsp", UUID.randomUUID())),
                300);

        assertThat(postReport(report).statusCode()).isEqualTo(200);
        assertThat(jdbc.queryForObject(
                        "SELECT differences::text FROM settlement_reports WHERE report_id = ?",
                        String.class,
                        reportId(report)))
                .contains("UNKNOWN_TYPE");
    }

    // --- Helpers.

    private String filedNetworkId(String id) {
        return jdbc.queryForObject("SELECT network_dispute_id FROM card_disputes WHERE id = ?", String.class, uuid(id));
    }

    private String openDispute(String payment) {
        String id = ApiClient.json(dispute(payment, null, UUID.randomUUID().toString()))
                .get("id")
                .asString();
        assertThat(disputes.fileOnce()).isEqualTo(1);
        return id;
    }

    private ObjectNode filedAtNetwork(String id) {
        // What the network holds after a filing whose answer we never got.
        NETWORK.mode = FakeNetwork.Mode.OK;
        jdbc.update("UPDATE card_disputes SET next_attempt_at = now() + interval '1 hour' WHERE id = ?", uuid(id));
        try {
            HttpResponse<String> filed = java.net.http.HttpClient.newHttpClient()
                    .send(
                            java.net.http.HttpRequest.newBuilder(
                                            java.net.URI.create(NETWORK.url() + "/issuer/v1/disputes"))
                                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString("""
                                            {"issuerDisputeId": "%s", "originalMessageId": "nw-x",
                                             "amount": {"amountMinor": 1, "currency": "EUR"}, "reasonCode": "FRAUD"}
                                            """.formatted(id)))
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertThat(filed.statusCode()).isEqualTo(201);
        } catch (IOException | InterruptedException e) {
            throw new AssertionError(e);
        }
        return NETWORK.byIssuerDisputeId(id);
    }

    private HttpResponse<String> dispute(String transactionId, Long amount, String key) {
        String body = amount == null
                ? "{\"transactionId\": \"%s\", \"reasonCode\": \"NOT_RECEIVED\", \"note\": \"Never arrived\"}"
                        .formatted(transactionId)
                : "{\"transactionId\": \"%s\", \"reasonCode\": \"NOT_RECEIVED\", \"amountMinor\": %d}"
                        .formatted(transactionId, amount);
        return api.post("/v1/disputes")
                .bearer(user.token())
                .idempotencyKey(key)
                .body(body)
                .send();
    }

    private JsonNode get(String id) {
        return ApiClient.json(api.get("/v1/disputes/" + id).bearer(user.token()).send());
    }

    private HttpResponse<String> step(String id, String step, int status) {
        HttpResponse<String> response = api.post("/v1/disputes/" + id + "/" + step)
                .bearer(user.token())
                .idempotencyKey(UUID.randomUUID().toString())
                .send();
        assertThat(response.statusCode()).isEqualTo(status);
        return response;
    }

    private void update(String event, JsonNode dispute) {
        String body = "{\"updateId\": \"%s\", \"event\": \"%s\", \"dispute\": %s}"
                .formatted(
                        PublicId.encode("dsu", UUID.randomUUID()), event, FakeNetwork.JSON.writeValueAsString(dispute));
        HttpResponse<String> response = network("/network/v1/dispute-updates", body);
        assertThat(response.statusCode()).isEqualTo(200);
    }

    private HttpResponse<String> network(String path, String body) {
        return api.post(path)
                .against(ApiClient.NETWORK)
                .bearer(NETWORK_KEY)
                .body(body)
                .send();
    }

    /** Authorizes and clears a payment in full; returns its CARD_PAYMENT transaction. */
    private String pay(long amountMinor) {
        String auth = authorize(amountMinor);
        clearing(auth, amountMinor, "SALE");
        return transactionOf(auth);
    }

    private void refund(String paymentTransaction, long amountMinor) {
        String auth = jdbc.queryForObject(
                "SELECT message_id FROM card_authorizations WHERE hold_transaction_id = ?",
                String.class,
                uuid(paymentTransaction));
        clearing(auth, amountMinor, "REFUND");
    }

    private String transactionOf(String auth) {
        UUID hold = jdbc.queryForObject(
                "SELECT hold_transaction_id FROM card_authorizations WHERE message_id = ?", UUID.class, auth);
        return PublicId.encode(PublicId.TRANSACTION, hold);
    }

    private String authorize(long amountMinor) {
        String id = "nw-" + UUID.randomUUID();
        HttpResponse<String> response =
                network("/network/v1/authorizations", """
                {"messageId": "%s", "stan": "000001", "rrn": "000000000001", "acquirerId": "acq-test",
                 "pan": "%s", "expMonth": %d, "expYear": %d,
                 "amount": {"amountMinor": %d, "currency": "EUR"}, "entryMode": "CONTACTLESS",
                 "merchant": {"name": "Coffee Corner", "mcc": "5814", "city": "Lisboa", "country": "PT"},
                 "transmittedAt": "2026-12-07T10:00:00.000Z"}
                """.formatted(id, pan, expMonth, expYear, amountMinor));
        assertThat(ApiClient.json(response).get("responseCode").asString()).isEqualTo("00");
        return id;
    }

    private void reverseAll(String paymentTransaction) {
        String auth = jdbc.queryForObject(
                "SELECT message_id FROM card_authorizations WHERE hold_transaction_id = ?",
                String.class,
                uuid(paymentTransaction));
        network("/network/v1/reversals", """
                {"messageId": "nwr-%s", "originalMessageId": "%s", "reason": "CANCELLED",
                 "transmittedAt": "2026-12-07T10:00:05.000Z"}
                """.formatted(UUID.randomUUID(), auth));
    }

    private void clearing(String auth, long amountMinor, String type) {
        String record = """
                {"clearingId": "%s", "originalMessageId": "%s", "authorizationCode": "A1B2C3",
                 "amount": {"amountMinor": %d, "currency": "EUR"}, "acquirerId": "acq-test", "type": "%s",
                 "merchant": {"name": "Coffee Corner", "mcc": "5814"}, "clearedAt": "2026-12-07T11:00:00.000Z"}
                """.formatted(PublicId.encode("clr", UUID.randomUUID()), auth, amountMinor, type);
        HttpResponse<String> response = network(
                "/network/v1/clearing-batches",
                "{\"batchId\": \"nwc-%s\", \"records\": [%s]}".formatted(UUID.randomUUID(), record));
        assertThat(response.statusCode()).isEqualTo(200);
    }

    private record Line(String json, long amount) {}

    private static Line disputeLine(String networkId, String type, long amount) {
        return new Line("""
                {"clearingId": "%s", "originalMessageId": "nw-x", "type": "%s", "disputeId": "%s",
                 "amount": {"amountMinor": %d, "currency": "EUR"}, "interchange": {"amountMinor": 0, "currency": "EUR"},
                 "schemeFee": {"amountMinor": 0, "currency": "EUR"}}
                """.formatted(PublicId.encode("clr", UUID.randomUUID()), type, networkId, amount), amount);
    }

    private static String report(Line... lines) {
        long gross = 0;
        StringBuilder json = new StringBuilder();
        for (Line l : lines) {
            gross += l.amount();
            json.append(json.isEmpty() ? "" : ",").append(l.json());
        }
        return report(json.toString(), gross, lines.length);
    }

    private static String report(String lineJson, long gross) {
        return report(lineJson, gross, 1);
    }

    private static String report(String lines, long gross, int count) {
        return """
                {"reportId": "%s", "cycleId": "%s", "businessDate": "2026-12-07", "currency": "EUR",
                 "rates": {"interchangeBps": 20, "schemeFeeBps": 1}, "recordCount": %d,
                 "gross": {"amountMinor": %d, "currency": "EUR"}, "interchange": {"amountMinor": 0, "currency": "EUR"},
                 "schemeFees": {"amountMinor": 0, "currency": "EUR"}, "net": {"amountMinor": %d, "currency": "EUR"},
                 "direction": "%s", "lines": [%s]}
                """.formatted(
                        PublicId.encode("str", UUID.randomUUID()),
                        PublicId.encode("stc", UUID.randomUUID()),
                        count,
                        gross,
                        Math.abs(gross),
                        gross > 0 ? "PAY" : "RECEIVE",
                        lines);
    }

    private static String reportId(String report) {
        return FakeNetwork.JSON.readTree(report).get("reportId").asString();
    }

    private HttpResponse<String> postReport(String report) {
        return network("/network/v1/settlement-reports", report);
    }

    private String reconciliation(String report) {
        return jdbc.queryForObject(
                "SELECT reconciliation FROM settlement_reports WHERE report_id = ?", String.class, reportId(report));
    }

    private long balance() {
        return TestUsers.balance(api, user, accountId);
    }

    private JsonNode transactions() {
        return ApiClient.json(api.get("/v1/accounts/" + accountId + "/transactions")
                        .bearer(user.token())
                        .send())
                .get("data");
    }

    private static UUID uuid(String publicId) {
        return PublicId.decode(publicId.substring(0, publicId.indexOf('_')), publicId)
                .orElseThrow();
    }
}
