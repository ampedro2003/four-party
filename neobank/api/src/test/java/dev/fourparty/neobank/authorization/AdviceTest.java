package dev.fourparty.neobank.authorization;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.neobank.ApiClient;
import dev.fourparty.neobank.IntegrationTest;
import dev.fourparty.neobank.TestUsers;
import dev.fourparty.neobank.ledger.LedgerInvariants;
import dev.fourparty.neobank.web.PublicId;
import java.net.http.HttpResponse;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;

/**
 * Stand-in advices (ADR 0045): the network approved a payment on Cais's behalf, and Cais must hold the
 * money now, whatever it would have answered. Every response is checked against issuer.yaml.
 */
@IntegrationTest
class AdviceTest {

    static final String NETWORK_KEY = "dev-network-key-change-me";

    @LocalServerPort
    int port;

    @Autowired
    TestUsers users;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    LedgerInvariants invariants;

    ApiClient api;
    TestUsers.CreatedUser user;
    String accountId;
    String pan;
    int expMonth;
    int expYear;

    @BeforeEach
    void setUp() {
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
        assertThat(invariants.cardHoldsDifference("EUR")).isZero();
        assertThat(invariants.authorizationsNotMatchingLedger()).isEmpty();
    }

    @Test
    void anAdviceForAnAuthorizationNeverSeenHoldsTheMoney() {
        String original = "nw-" + UUID.randomUUID();
        JsonNode answer = advise("nwa-" + UUID.randomUUID(), original, 2_500);

        assertThat(answer.get("outcome").asString()).isEqualTo("HELD");
        assertThat(balance()).isEqualTo(7_500);
        assertThat(jdbc.queryForObject(
                        "SELECT status || ' ' || response_code || ' ' || authorization_code || ' ' || stand_in"
                                + " FROM card_authorizations WHERE message_id = ?",
                        String.class,
                        original))
                .isEqualTo("APPROVED 00 S1T2N3 true");
    }

    @Test
    void theSameAdviceAgainChangesNothing() {
        String advice = "nwa-" + UUID.randomUUID();
        String original = "nw-" + UUID.randomUUID();
        advise(advice, original, 1_000);
        JsonNode again = advise(advice, original, 1_000);

        assertThat(again.get("outcome").asString()).isEqualTo("HELD");
        assertThat(balance()).isEqualTo(9_000);
    }

    @Test
    void anAuthorizationCaisApprovedItselfIsNotHeldTwice() {
        String original = "nw-" + UUID.randomUUID();
        assertThat(authorize(original, 1_200).get("responseCode").asString()).isEqualTo("00");

        assertThat(advise("nwa-" + UUID.randomUUID(), original, 1_200)
                        .get("outcome")
                        .asString())
                .isEqualTo("ALREADY_APPROVED");
        assertThat(balance()).isEqualTo(8_800);
    }

    @Test
    void anAuthorizationCaisDeclinedIsApprovedAnywayEvenPastTheBalance() {
        String original = "nw-" + UUID.randomUUID();
        // Cais declined for lack of funds, but its answer never reached the network, which stood in.
        assertThat(authorize(original, 12_000).get("responseCode").asString()).isEqualTo("51");

        assertThat(advise("nwa-" + UUID.randomUUID(), original, 12_000)
                        .get("outcome")
                        .asString())
                .isEqualTo("HELD");
        assertThat(balance()).isEqualTo(-2_000);
        assertThat(jdbc.queryForObject(
                        "SELECT status || ' ' || response_code || ' ' || stand_in FROM card_authorizations"
                                + " WHERE message_id = ?",
                        String.class,
                        original))
                .isEqualTo("APPROVED 00 true");

        // Clearing finds the hold like any other.
        String clearingId = PublicId.encode("clr", UUID.randomUUID());
        HttpResponse<String> cleared =
                post("/network/v1/clearing-batches", """
                {"batchId": "nwc-%s", "records": [
                  {"clearingId": "%s", "originalMessageId": "%s", "authorizationCode": "S1T2N3",
                   "amount": {"amountMinor": 12000, "currency": "EUR"}, "acquirerId": "acq-test",
                   "merchant": {"name": "Coffee Corner", "mcc": "5814"}, "clearedAt": "2026-12-24T11:00:00.000Z"}]}
                """.formatted(UUID.randomUUID(), clearingId, original));
        assertThat(cleared.statusCode()).isEqualTo(200);
        assertThat(jdbc.queryForObject(
                        "SELECT outcome FROM card_clearings WHERE original_message_id = ?", String.class, original))
                .isEqualTo("FROM_HOLD");
        assertThat(balance()).isEqualTo(-2_000);

        // Put the customer back above zero: other tests check that no customer is left negative.
        TestUsers.topUp(api, user, accountId, 2_000, UUID.randomUUID().toString());
    }

    @Test
    void aReversalThatCameFirstWins() {
        String original = "nw-" + UUID.randomUUID();
        reverse(original);

        assertThat(advise("nwa-" + UUID.randomUUID(), original, 3_000)
                        .get("outcome")
                        .asString())
                .isEqualTo("ALREADY_REVERSED");
        assertThat(balance()).isEqualTo(10_000);
    }

    @Test
    void aReversalAfterTheAdviceReleasesTheHold() {
        String original = "nw-" + UUID.randomUUID();
        advise("nwa-" + UUID.randomUUID(), original, 3_000);
        reverse(original);

        assertThat(balance()).isEqualTo(10_000);
    }

    @Test
    void anAdviceForACardCaisDoesntHaveHoldsNothing() {
        pan = "4895370000000000";
        assertThat(advise("nwa-" + UUID.randomUUID(), "nw-" + UUID.randomUUID(), 1_000)
                        .get("outcome")
                        .asString())
                .isEqualTo("UNKNOWN_CARD");
    }

    @Test
    void onlyTheNetworkMaySendAdvices() {
        HttpResponse<String> response = api.post("/network/v1/authorization-advices")
                .against(ApiClient.NETWORK)
                .body(adviceJson("nwa-" + UUID.randomUUID(), "nw-" + UUID.randomUUID(), 1_000))
                .send();
        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(balance()).isEqualTo(10_000);
    }

    // --- Helpers.

    private JsonNode advise(String adviceId, String originalMessageId, long amountMinor) {
        HttpResponse<String> response =
                post("/network/v1/authorization-advices", adviceJson(adviceId, originalMessageId, amountMinor));
        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode answer = ApiClient.json(response);
        assertThat(answer.get("messageId").asString()).isEqualTo(adviceId);
        return answer;
    }

    private String adviceJson(String adviceId, String originalMessageId, long amountMinor) {
        return """
                {"messageId": "%s", "originalMessageId": "%s", "stan": "000001", "rrn": "000000000001",
                 "acquirerId": "acq-test", "pan": "%s", "expMonth": %d, "expYear": %d,
                 "amount": {"amountMinor": %d, "currency": "EUR"}, "entryMode": "CONTACTLESS",
                 "merchant": {"name": "Coffee Corner", "mcc": "5814", "city": "Lisboa", "country": "PT"},
                 "authorizationCode": "S1T2N3", "approvedAt": "2026-12-24T10:00:03.000Z",
                 "reason": "ISSUER_UNAVAILABLE", "transmittedAt": "2026-12-24T10:05:00.000Z"}
                """.formatted(adviceId, originalMessageId, pan, expMonth, expYear, amountMinor);
    }

    private JsonNode authorize(String messageId, long amountMinor) {
        HttpResponse<String> response =
                post("/network/v1/authorizations", """
                {"messageId": "%s", "stan": "000001", "rrn": "000000000001", "acquirerId": "acq-test",
                 "pan": "%s", "expMonth": %d, "expYear": %d,
                 "amount": {"amountMinor": %d, "currency": "EUR"}, "entryMode": "CONTACTLESS",
                 "merchant": {"name": "Coffee Corner", "mcc": "5814", "city": "Lisboa", "country": "PT"},
                 "transmittedAt": "2026-12-24T10:00:00.000Z"}
                """.formatted(messageId, pan, expMonth, expYear, amountMinor));
        assertThat(response.statusCode()).isEqualTo(200);
        return ApiClient.json(response);
    }

    private void reverse(String originalMessageId) {
        assertThat(post("/network/v1/reversals", """
                        {"messageId": "nwr-%s", "originalMessageId": "%s", "reason": "TIMEOUT",
                         "transmittedAt": "2026-12-24T10:00:05.000Z"}
                        """.formatted(UUID.randomUUID(), originalMessageId))
                        .statusCode())
                .isEqualTo(200);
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
}
