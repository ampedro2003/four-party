package dev.fourparty.neobank.authorization;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.neobank.ApiClient;
import dev.fourparty.neobank.IntegrationTest;
import dev.fourparty.neobank.TestUsers;
import dev.fourparty.neobank.ledger.LedgerInvariants;
import dev.fourparty.neobank.web.PublicId;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;

/**
 * Clearing, hold expiry and settlement on the issuer side (N5 design; ADR 0030), driven through the
 * issuer interface as the network would. Responses are checked against issuer.yaml, and every test
 * ends with the ledger invariants, the new ones included.
 */
@IntegrationTest
class ClearingTest {

    static final String NETWORK_KEY = "dev-network-key-change-me";

    @LocalServerPort
    int port;

    @Autowired
    TestUsers users;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    LedgerInvariants invariants;

    @Autowired
    AuthorizationService authorizations;

    ApiClient api;
    TestUsers.CreatedUser user;
    String accountId;
    String cardId;
    String pan;
    int expMonth;
    int expYear;

    @BeforeEach
    void setUp() {
        api = new ApiClient(port);
        user = users.active(api);
        accountId = TestUsers.mainAccountId(api, user);
        TestUsers.topUp(api, user, accountId, 10_000, UUID.randomUUID().toString());
        cardId = ApiClient.json(api.post("/v1/cards")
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
        assertThat(invariants.cardHoldsDifference("EUR")).isZero();
        assertThat(invariants.authorizationsNotMatchingLedger()).isEmpty();
        assertThat(invariants.clearingsNotMatchingLedger()).isEmpty();
        assertThat(invariants.networkSettlementDifference("EUR")).isZero();
        assertThat(invariants.refundsNotMatchingLedger()).isEmpty();
    }

    @Test
    void aClearedPaymentStillCountsTowardsTheDailyLimit() {
        assertThat(api.patch("/v1/cards/" + cardId)
                        .bearer(user.token())
                        .body("{\"limits\": {\"perPaymentMinor\": 3000, \"dailyMinor\": 5000}}")
                        .send()
                        .statusCode())
                .isEqualTo(200);
        String auth = authorize(3_000);
        clear(record(clearingId(), auth, 2_500)); // captured for less than it held

        assertThat(responseCode(2_501)).isEqualTo("61");
        assertThat(responseCode(2_500)).isEqualTo("00");
    }

    @Test
    void aFullCaptureTurnsTheHoldIntoACompletedPayment() {
        String auth = authorize(1_200);

        clear(record(clearingId(), auth, 1_200));

        assertThat(balance()).isEqualTo(8_800);
        JsonNode payment = transactions().get(0);
        assertThat(payment.get("type").asString()).isEqualTo("CARD_PAYMENT");
        assertThat(payment.get("cardPayment").get("status").asString()).isEqualTo("COMPLETED");
        assertThat(status(auth)).isEqualTo("CLEARED");
    }

    @Test
    void aPartialCaptureReleasesTheRest() {
        String auth = authorize(1_200);

        clear(record(clearingId(), auth, 1_000));

        assertThat(balance()).isEqualTo(9_000);
        JsonNode released = transactions().get(0);
        assertThat(released.get("type").asString()).isEqualTo("CARD_PAYMENT_REVERSAL");
        assertThat(released.get("amount").get("amountMinor").asLong()).isEqualTo(200);
        assertThat(released.get("cardPayment").get("status").asString()).isEqualTo("RELEASED");
        assertThat(transactions().get(1).get("cardPayment").get("status").asString())
                .isEqualTo("COMPLETED");
    }

    @Test
    void aBatchDeliveredTwiceAtOnceIsAppliedOnce() throws Exception {
        String auth = authorize(700);
        String batch = batch("nwc-" + UUID.randomUUID(), record(clearingId(), auth, 700));

        var first = CompletableFuture.supplyAsync(() -> post("/network/v1/clearing-batches", batch));
        var second = CompletableFuture.supplyAsync(() -> post("/network/v1/clearing-batches", batch));

        assertThat(first.get().statusCode()).isEqualTo(200);
        assertThat(second.get().statusCode()).isEqualTo(200);
        assertThat(balance()).isEqualTo(9_300);
        assertThat(count("SELECT count(*) FROM card_clearings WHERE original_message_id = ?", auth))
                .isEqualTo(1);
    }

    @Test
    void clearingAfterAReversalDebitsTheCustomerAgain() {
        String auth = authorize(1_200);
        reverse(auth);
        assertThat(balance()).isEqualTo(10_000);

        clear(record(clearingId(), auth, 1_200));

        assertThat(balance()).isEqualTo(8_800);
        JsonNode late = transactions().get(0);
        assertThat(late.get("type").asString()).isEqualTo("CARD_CLEARING");
        assertThat(late.get("direction").asString()).isEqualTo("DEBIT");
        assertThat(late.get("cardPayment").get("status").asString()).isEqualTo("COMPLETED");
        assertThat(status(auth)).isEqualTo("REVERSED");
    }

    @Test
    void anOldHoldExpiresAndALateClearingStillDebits() {
        String auth = authorize(2_000);
        jdbc.update("UPDATE card_authorizations SET created_at = now() - interval '8 days' WHERE message_id = ?", auth);

        assertThat(authorizations.expireHolds(Duration.ofDays(7), 1_000)).isGreaterThanOrEqualTo(1);
        assertThat(status(auth)).isEqualTo("EXPIRED");
        assertThat(balance()).isEqualTo(10_000);
        assertThat(transactions().get(0).get("description").asString()).isEqualTo("Expired: Coffee Corner");

        clear(record(clearingId(), auth, 2_000));
        assertThat(balance()).isEqualTo(8_000);
    }

    @Test
    void aLateClearingMayTakeTheBalanceNegative() {
        String auth = authorize(6_000);
        reverse(auth);
        authorize(9_000); // the released money is spent again

        clear(record(clearingId(), auth, 6_000));

        assertThat(balance()).isEqualTo(10_000 - 9_000 - 6_000);
        // Put it back, or the shared database fails the negative-balance invariant for every test.
        TestUsers.topUp(api, user, accountId, 5_000, UUID.randomUUID().toString());
    }

    @Test
    void anUnknownRecordIsKeptAsUnmatchedAndPostsNothing() {
        String id = clearingId();

        clear(record(id, "nw-unknown-" + UUID.randomUUID(), 500));

        assertThat(balance()).isEqualTo(10_000);
        assertThat(jdbc.queryForObject("SELECT outcome FROM card_clearings WHERE clearing_id = ?", String.class, id))
                .isEqualTo("UNMATCHED");
    }

    @Test
    void aReversalAfterClearingChangesNothing() {
        String auth = authorize(900);
        clear(record(clearingId(), auth, 900));

        reverse(auth);

        assertThat(balance()).isEqualTo(9_100);
        assertThat(status(auth)).isEqualTo("CLEARED");
    }

    @Test
    void aMatchingSettlementReportIsBookedOnce() {
        String a = clearingId();
        String b = clearingId();
        clear(record(a, authorize(1_000), 1_000), record(b, authorize(6_250), 6_250));
        long network = invariants.internalBalance("NETWORK_SETTLEMENT_EUR");
        long income = invariants.internalBalance("INTERCHANGE_INCOME_EUR");
        // Interchange 20 bps: 2 and 12.5 → 13. Issuer fee 1 bp: 0.1 → 0 and 0.625 → 1.
        String report = report(line(a, 1_000, 2, 0), line(b, 6_250, 13, 1));

        assertThat(post("/network/v1/settlement-reports", report).statusCode()).isEqualTo(200);
        assertThat(post("/network/v1/settlement-reports", report).statusCode()).isEqualTo(200);

        String id = ApiClient.json(post("/network/v1/settlement-reports", report))
                .get("reportId")
                .asString();
        assertThat(jdbc.queryForObject(
                        "SELECT reconciliation FROM settlement_reports WHERE report_id = ?", String.class, id))
                .isEqualTo("MATCHED");
        assertThat(invariants.internalBalance("NETWORK_SETTLEMENT_EUR")).isEqualTo(network - 7_250);
        assertThat(invariants.internalBalance("INTERCHANGE_INCOME_EUR")).isEqualTo(income + 15);
    }

    @Test
    void aReportWithAWrongFeeIsBookedButMismatched() {
        String a = clearingId();
        clear(record(a, authorize(1_000), 1_000));

        HttpResponse<String> response = post("/network/v1/settlement-reports", report(line(a, 1_000, 3, 0)));

        String id = ApiClient.json(response).get("reportId").asString();
        assertThat(jdbc.queryForObject(
                        "SELECT reconciliation FROM settlement_reports WHERE report_id = ?", String.class, id))
                .isEqualTo("MISMATCHED");
        assertThat(jdbc.queryForObject(
                        "SELECT differences::text FROM settlement_reports WHERE report_id = ?", String.class, id))
                .contains("INTERCHANGE_MISMATCH");
    }

    @Test
    void aReportThatDoesNotAddUpIsRefused() {
        String a = clearingId();
        clear(record(a, authorize(1_000), 1_000));
        String broken = report(line(a, 1_000, 2, 0))
                .replace("\"gross\": {\"amountMinor\": 1000", "\"gross\": {\"amountMinor\": 1001");

        assertThat(post("/network/v1/settlement-reports", broken).statusCode()).isEqualTo(400);
    }

    @Test
    void aRepeatedLineIsBookedAsMismatchedNotRefused() {
        String a = clearingId();
        clear(record(a, authorize(500), 500));

        // The repeat counts in the totals, so the report agrees with itself: booked as reported, flagged.
        HttpResponse<String> response =
                post("/network/v1/settlement-reports", report(line(a, 500, 1, 0), line(a, 500, 1, 0)));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(differences(ApiClient.json(response).get("reportId").asString()))
                .contains("DUPLICATE_LINE");
    }

    @Test
    void aClearingInTwoReportsIsFlaggedInTheSecond() {
        String a = clearingId();
        clear(record(a, authorize(700), 700));
        post("/network/v1/settlement-reports", report(line(a, 700, 1, 0)));

        HttpResponse<String> again = post("/network/v1/settlement-reports", report(line(a, 700, 1, 0)));

        assertThat(again.statusCode()).isEqualTo(200);
        assertThat(differences(ApiClient.json(again).get("reportId").asString()))
                .contains("ALREADY_SETTLED");
    }

    @Test
    void aReportInTwoCurrenciesIsRefused() {
        String a = clearingId();
        clear(record(a, authorize(1_000), 1_000));
        String mixed = report(line(a, 1_000, 2, 0))
                .replace(
                        "\"interchange\": {\"amountMinor\": 2, \"currency\": \"EUR\"}",
                        "\"interchange\": {\"amountMinor\": 2, \"currency\": \"USD\"}");

        assertThat(mixed).contains("USD");
        assertThat(post("/network/v1/settlement-reports", mixed).statusCode()).isEqualTo(400);
    }

    @Test
    void aReportWithAZeroLineIsRefused() {
        assertThat(post("/network/v1/settlement-reports", report(line(clearingId(), 0, 0, 0)))
                        .statusCode())
                .isEqualTo(400);
    }

    @Test
    void aLateClearingOnAClosedAccountIsBookedToCardLosses() {
        String released = authorize(4_000);
        reverse(released);
        clear(record(clearingId(), authorize(10_000), 10_000)); // spends everything: the account can close
        assertThat(api.post("/v1/users/me/close")
                        .bearer(user.token())
                        .idempotencyKey(UUID.randomUUID().toString())
                        .send()
                        .statusCode())
                .isEqualTo(200);
        long losses = invariants.internalBalance("CARD_LOSSES_EUR");
        String id = clearingId();

        clear(record(id, released, 4_000));

        assertThat(jdbc.queryForObject("SELECT outcome FROM card_clearings WHERE clearing_id = ?", String.class, id))
                .isEqualTo("LATE_CLOSED");
        assertThat(invariants.internalBalance("CARD_LOSSES_EUR")).isEqualTo(losses - 4_000);
        assertThat(jdbc.queryForObject(
                        "SELECT balance_minor FROM accounts WHERE id = (SELECT account_id FROM card_authorizations"
                                + " WHERE message_id = ?)",
                        Long.class,
                        released))
                .isZero();
    }

    @Test
    void aRefundCreditsTheCustomerUpToWhatWasCleared() {
        String auth = authorize(3_000);
        clear(record(clearingId(), auth, 2_500)); // 500 released
        String first = clearingId();
        String tooMuch = clearingId();

        clear(refund(first, auth, 1_000));
        clear(refund(tooMuch, auth, 1_501), refund(clearingId(), auth, 1_500));

        assertThat(balance()).isEqualTo(10_000 - 2_500 + 1_000 + 1_500);
        assertThat(outcome(first)).isEqualTo("REFUND");
        assertThat(outcome(tooMuch)).isEqualTo("UNMATCHED");
        JsonNode latest = transactions().get(0);
        assertThat(latest.get("type").asString()).isEqualTo("CARD_REFUND");
        assertThat(latest.get("direction").asString()).isEqualTo("CREDIT");
        assertThat(latest.get("description").asString()).isEqualTo("Refund: Coffee Corner");
        assertThat(latest.get("cardPayment").get("status").asString()).isEqualTo("REFUNDED");
    }

    @Test
    void aRefundForAPaymentNotClearedPostsNothing() {
        String auth = authorize(1_000);
        String id = clearingId();

        clear(refund(id, auth, 500), refund(clearingId(), "nw-unknown", 500));

        assertThat(outcome(id)).isEqualTo("UNMATCHED");
        assertThat(balance()).isEqualTo(9_000); // still held, nothing credited
    }

    @Test
    void aRefundDeliveredTwiceIsAppliedOnce() {
        String auth = authorize(2_000);
        clear(record(clearingId(), auth, 2_000));
        String batch = batch("nwc-" + UUID.randomUUID(), refund(clearingId(), auth, 700));

        assertThat(post("/network/v1/clearing-batches", batch).statusCode()).isEqualTo(200);
        assertThat(post("/network/v1/clearing-batches", batch).statusCode()).isEqualTo(200);

        assertThat(balance()).isEqualTo(10_000 - 2_000 + 700);
    }

    @Test
    void aRefundForAClosedAccountWaitsInUnappliedRefunds() {
        String auth = authorize(10_000);
        clear(record(clearingId(), auth, 10_000));
        assertThat(api.post("/v1/users/me/close")
                        .bearer(user.token())
                        .idempotencyKey(UUID.randomUUID().toString())
                        .send()
                        .statusCode())
                .isEqualTo(200);
        long unapplied = invariants.internalBalance("UNAPPLIED_REFUNDS_EUR");
        String id = clearingId();

        clear(refund(id, auth, 4_000));

        assertThat(outcome(id)).isEqualTo("REFUND_CLOSED");
        assertThat(invariants.internalBalance("UNAPPLIED_REFUNDS_EUR")).isEqualTo(unapplied + 4_000);
    }

    @Test
    void aReportWithMoreRefundsThanSalesIsReceivedAndMatched() {
        String auth = authorize(5_000);
        String sale = clearingId();
        clear(record(sale, auth, 5_000));
        post("/network/v1/settlement-reports", report(line(sale, 5_000, 10, 1)));
        String refund = clearingId();
        clear(refund(refund, auth, 5_000));
        long network = invariants.internalBalance("NETWORK_SETTLEMENT_EUR");
        long income = invariants.internalBalance("INTERCHANGE_INCOME_EUR");
        long bank = invariants.internalBalance("SETTLEMENT_BANK_EUR");

        // Refund 5 000: interchange 10 goes back to the acquirer; our fee 0.5 → 1 is still charged.
        String report = report(refundLine(refund, -5_000, -10, 1));
        HttpResponse<String> response = post("/network/v1/settlement-reports", report);

        assertThat(response.statusCode()).isEqualTo(200);
        String id = ApiClient.json(response).get("reportId").asString();
        assertThat(jdbc.queryForObject(
                        "SELECT reconciliation FROM settlement_reports WHERE report_id = ?", String.class, id))
                .isEqualTo("MATCHED");
        assertThat(jdbc.queryForObject(
                        "SELECT direction FROM settlement_reports WHERE report_id = ?", String.class, id))
                .isEqualTo("RECEIVE");
        assertThat(invariants.internalBalance("NETWORK_SETTLEMENT_EUR")).isEqualTo(network + 5_000);
        assertThat(invariants.internalBalance("INTERCHANGE_INCOME_EUR")).isEqualTo(income - 10);
        assertThat(invariants.internalBalance("SETTLEMENT_BANK_EUR")).isEqualTo(bank - (5_000 - 10 - 1));
    }

    @Test
    void aRefundLineSettledAsASaleIsMismatched() {
        String auth = authorize(2_000);
        clear(record(clearingId(), auth, 2_000));
        String refund = clearingId();
        clear(refund(refund, auth, 1_000));

        // The network calls our refund a refund but with the wrong sign: the report doesn't add up as a refund.
        assertThat(post("/network/v1/settlement-reports", report(refundLine(refund, 1_000, 2, 0)))
                        .statusCode())
                .isEqualTo(400);
        // Settled as a sale: booked as the report says, flagged for a human.
        HttpResponse<String> asSale = post("/network/v1/settlement-reports", report(line(refund, 1_000, 2, 0)));
        String id = ApiClient.json(asSale).get("reportId").asString();
        assertThat(jdbc.queryForObject(
                        "SELECT reconciliation FROM settlement_reports WHERE report_id = ?", String.class, id))
                .isEqualTo("MISMATCHED");
    }

    // --- Helpers.

    private String outcome(String clearingId) {
        return jdbc.queryForObject(
                "SELECT outcome FROM card_clearings WHERE clearing_id = ?", String.class, clearingId);
    }

    private static String refund(String clearingId, String originalMessageId, long amountMinor) {
        return record(clearingId, originalMessageId, amountMinor)
                .replace("\"clearedAt\"", "\"type\": \"REFUND\", \"clearedAt\"");
    }

    private static Line refundLine(String clearingId, long amount, long interchange, long fee) {
        Line sale = line(clearingId, amount, interchange, fee);
        return new Line(
                sale.json().replace("\"schemeFee\"", "\"type\": \"REFUND\", \"schemeFee\""), amount, interchange, fee);
    }

    private String authorize(long amountMinor) {
        String id = "nw-" + UUID.randomUUID();
        HttpResponse<String> response =
                post("/network/v1/authorizations", """
                {"messageId": "%s", "stan": "000001", "rrn": "000000000001", "acquirerId": "acq-test",
                 "pan": "%s", "expMonth": %d, "expYear": %d,
                 "amount": {"amountMinor": %d, "currency": "EUR"}, "entryMode": "CONTACTLESS",
                 "merchant": {"name": "Coffee Corner", "mcc": "5814", "city": "Lisboa", "country": "PT"},
                 "transmittedAt": "2026-12-07T10:00:00.000Z"}
                """.formatted(id, pan, expMonth, expYear, amountMinor));
        assertThat(ApiClient.json(response).get("responseCode").asString()).isEqualTo("00");
        return id;
    }

    private String responseCode(long amountMinor) {
        HttpResponse<String> response = post(
                "/network/v1/authorizations", """
                {"messageId": "nw-%s", "stan": "000001", "rrn": "000000000001", "acquirerId": "acq-test",
                 "pan": "%s", "expMonth": %d, "expYear": %d,
                 "amount": {"amountMinor": %d, "currency": "EUR"}, "entryMode": "CONTACTLESS",
                 "merchant": {"name": "Coffee Corner", "mcc": "5814", "city": "Lisboa", "country": "PT"},
                 "transmittedAt": "2026-12-07T10:00:00.000Z"}
                """.formatted(UUID.randomUUID(), pan, expMonth, expYear, amountMinor));
        return ApiClient.json(response).get("responseCode").asString();
    }

    private void reverse(String originalMessageId) {
        assertThat(post("/network/v1/reversals", """
                        {"messageId": "nwr-%s", "originalMessageId": "%s", "reason": "CANCELLED",
                         "transmittedAt": "2026-12-07T10:00:05.000Z"}
                        """.formatted(UUID.randomUUID(), originalMessageId))
                        .statusCode())
                .isEqualTo(200);
    }

    private static String clearingId() {
        return PublicId.encode("clr", UUID.randomUUID());
    }

    private static String record(String clearingId, String originalMessageId, long amountMinor) {
        return """
                {"clearingId": "%s", "originalMessageId": "%s", "authorizationCode": "A1B2C3",
                 "amount": {"amountMinor": %d, "currency": "EUR"}, "acquirerId": "acq-test",
                 "merchant": {"name": "Coffee Corner", "mcc": "5814"}, "clearedAt": "2026-12-07T11:00:00.000Z"}
                """.formatted(clearingId, originalMessageId, amountMinor);
    }

    private static String batch(String batchId, String... records) {
        return "{\"batchId\": \"%s\", \"records\": [%s]}".formatted(batchId, String.join(",", records));
    }

    private void clear(String... records) {
        HttpResponse<String> response =
                post("/network/v1/clearing-batches", batch("nwc-" + UUID.randomUUID(), records));
        assertThat(response.statusCode()).isEqualTo(200);
    }

    private record Line(String json, long amount, long interchange, long fee) {}

    private static Line line(String clearingId, long amount, long interchange, long fee) {
        return new Line("""
                {"clearingId": "%s", "originalMessageId": "nw-x", "amount": {"amountMinor": %d, "currency": "EUR"},
                 "interchange": {"amountMinor": %d, "currency": "EUR"}, "schemeFee": {"amountMinor": %d, "currency": "EUR"}}
                """.formatted(clearingId, amount, interchange, fee), amount, interchange, fee);
    }

    private static String report(Line... lines) {
        long gross = 0;
        long interchange = 0;
        long fees = 0;
        StringBuilder json = new StringBuilder();
        for (Line l : lines) {
            gross += l.amount();
            interchange += l.interchange();
            fees += l.fee();
            json.append(json.isEmpty() ? "" : ",").append(l.json());
        }
        return """
                {"reportId": "%s", "cycleId": "%s", "businessDate": "2026-12-07", "currency": "EUR",
                 "rates": {"interchangeBps": 20, "schemeFeeBps": 1}, "recordCount": %d,
                 "gross": {"amountMinor": %d, "currency": "EUR"}, "interchange": {"amountMinor": %d, "currency": "EUR"},
                 "schemeFees": {"amountMinor": %d, "currency": "EUR"}, "net": {"amountMinor": %d, "currency": "EUR"},
                 "direction": "%s", "lines": [%s]}
                """.formatted(
                        PublicId.encode("str", UUID.randomUUID()),
                        PublicId.encode("stc", UUID.randomUUID()),
                        lines.length,
                        gross,
                        interchange,
                        fees,
                        Math.abs(gross - interchange + fees),
                        gross - interchange + fees > 0 ? "PAY" : "RECEIVE",
                        json);
    }

    private HttpResponse<String> post(String path, String body) {
        return api.post(path)
                .against(ApiClient.NETWORK)
                .bearer(NETWORK_KEY)
                .body(body)
                .send();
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

    private String status(String messageId) {
        return jdbc.queryForObject(
                "SELECT status FROM card_authorizations WHERE message_id = ?", String.class, messageId);
    }

    private String differences(String reportId) {
        return jdbc.queryForObject(
                "SELECT differences::text FROM settlement_reports WHERE report_id = ?", String.class, reportId);
    }

    private long count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }
}
