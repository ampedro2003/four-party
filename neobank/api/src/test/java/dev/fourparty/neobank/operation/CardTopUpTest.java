package dev.fourparty.neobank.operation;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.neobank.ApiClient;
import dev.fourparty.neobank.IntegrationTest;
import dev.fourparty.neobank.TestUsers;
import dev.fourparty.neobank.ledger.LedgerInvariants;
import dev.fourparty.neobank.rail.CardProvider;
import dev.fourparty.neobank.web.PublicId;
import java.net.http.HttpResponse;
import java.time.Year;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;

/**
 * Card top-ups end to end (N2 design; ADR 0014): the request, then the worker against the fake card
 * provider, step by step. No money moves before the charge is approved.
 */
@IntegrationTest
class CardTopUpTest {

    @LocalServerPort
    int port;

    @Autowired
    TestUsers users;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    LedgerInvariants invariants;

    @Autowired
    OperationWorker worker;

    @Autowired
    CardProvider provider;

    ApiClient api;
    TestUsers.CreatedUser user;
    String accountId;

    @BeforeEach
    void setUp() {
        api = new ApiClient(port);
        user = users.active(api);
        accountId = TestUsers.mainAccountId(api, user);
    }

    @AfterEach
    void moneyStillAddsUp() {
        assertThat(invariants.balancesNotMatchingEntries()).isEmpty();
        assertThat(invariants.unbalancedTransactions()).isEmpty();
        assertThat(invariants.cardProviderDifference("EUR")).isZero();
    }

    @Test
    void anApprovedChargeAddsTheMoney() {
        String card = link("4242424242424242");
        HttpResponse<String> response = topUp(card, 2_500, UUID.randomUUID().toString());

        JsonNode op = ApiClient.json(response);
        assertThat(response.statusCode()).isEqualTo(202);
        assertThat(op.get("kind").asString()).isEqualTo("CARD_TOP_UP");
        assertThat(op.get("status").asString()).isEqualTo("PENDING");
        assertThat(op.get("fundingCardId").asString()).isEqualTo(card);
        assertThat(TestUsers.balance(api, user, accountId)).isZero(); // nothing before approval

        String id = op.get("id").asString();
        step(id);
        assertThat(status(id)).isEqualTo("SUBMITTED");
        assertThat(TestUsers.balance(api, user, accountId)).isZero();

        step(id);
        assertThat(status(id)).isEqualTo("COMPLETED");
        assertThat(TestUsers.balance(api, user, accountId)).isEqualTo(2_500);

        JsonNode entry = history().get(0);
        assertThat(entry.get("type").asString()).isEqualTo("CARD_TOP_UP");
        assertThat(entry.get("description").asString()).isEqualTo("From Visa ••4242");
        assertThat(entry.get("operation").get("id").asString()).isEqualTo(id);
    }

    @Test
    void aCardDeclinedAtOnceFailsAndMovesNothing() {
        String id =
                idOf(topUp(link("4000000000000002"), 1_000, UUID.randomUUID().toString()));

        step(id);

        JsonNode op = operation(id);
        assertThat(op.get("status").asString()).isEqualTo("FAILED");
        assertThat(op.get("failureCode").asString()).isEqualTo("CARD_DECLINED");
        assertThat(TestUsers.balance(api, user, accountId)).isZero();
        assertThat(history()).isEmpty();
    }

    @Test
    void aCardDeclinedLaterFailsAndMovesNothing() {
        String id =
                idOf(topUp(link("4000000000009995"), 1_000, UUID.randomUUID().toString()));

        step(id);
        step(id);

        JsonNode op = operation(id);
        assertThat(op.get("status").asString()).isEqualTo("FAILED");
        assertThat(op.get("failureCode").asString()).isEqualTo("CARD_INSUFFICIENT_FUNDS");
        assertThat(TestUsers.balance(api, user, accountId)).isZero();
    }

    @Test
    void aLostAnswerIsAskedAgainAndTheCardIsChargedOnce() {
        String id =
                idOf(topUp(link("4242424242424242"), 1_013, UUID.randomUUID().toString()));

        step(id); // the provider took the charge; the answer was lost
        assertThat(status(id)).isEqualTo("PENDING");
        step(id); // asked again with the same key: the same charge
        step(id);

        assertThat(status(id)).isEqualTo("COMPLETED");
        assertThat(TestUsers.balance(api, user, accountId)).isEqualTo(1_013);
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM fake_card_charges WHERE idempotency_key = ?",
                        Integer.class,
                        uuid(id).toString()))
                .isEqualTo(1);
    }

    @Test
    void givingUpCancelsAtTheProviderSoALateChargeIsRefused() {
        String card = link("4242424242424242");
        String id = idOf(topUp(card, 900, UUID.randomUUID().toString()));
        jdbc.update("UPDATE external_operations SET created_at = now() - interval '1 hour' WHERE id = ?", uuid(id));

        step(id);

        JsonNode op = operation(id);
        assertThat(op.get("status").asString()).isEqualTo("FAILED");
        assertThat(op.get("failureCode").asString()).isEqualTo("RAIL_UNAVAILABLE");
        String token = jdbc.queryForObject(
                "SELECT token FROM funding_cards WHERE id = ?", String.class, uuid(card, PublicId.FUNDING_CARD));
        assertThat(provider.charge(uuid(id).toString(), token, 900, "EUR"))
                .isInstanceOf(CardProvider.ChargeResult.Declined.class);
        assertThat(TestUsers.balance(api, user, accountId)).isZero();
    }

    @Test
    void anApprovedChargeStillArrivesIfTheAccountWasFrozenMeanwhile() {
        String id = idOf(topUp(link("4242424242424242"), 700, UUID.randomUUID().toString()));
        step(id);
        jdbc.update("UPDATE accounts SET status = 'FROZEN' WHERE id = ?", uuid(accountId, PublicId.ACCOUNT));

        step(id);

        assertThat(status(id)).isEqualTo("COMPLETED");
        jdbc.update("UPDATE accounts SET status = 'ACTIVE' WHERE id = ?", uuid(accountId, PublicId.ACCOUNT));
        assertThat(TestUsers.balance(api, user, accountId)).isEqualTo(700);
    }

    @Test
    void closingWaitsForATopUpInProgress() {
        idOf(topUp(link("4242424242424242"), 700, UUID.randomUUID().toString()));

        HttpResponse<String> close = api.post("/v1/users/me/close")
                .bearer(user.token())
                .idempotencyKey(UUID.randomUUID().toString())
                .send();

        assertThat(code(close)).isEqualTo("OPERATIONS_IN_PROGRESS");
    }

    @Test
    void theRequestsRules() {
        String card = link("4242424242424242");
        for (long amount : new long[] {0, 1_000_001}) {
            assertThat(code(topUp(card, amount, UUID.randomUUID().toString()))).isEqualTo("AMOUNT_OUT_OF_RANGE");
        }
        assertThat(code(topUp(
                        "card_01JDQ7ZK3M8X4VYB2N6T9RCWHF",
                        100,
                        UUID.randomUUID().toString())))
                .isEqualTo("NOT_FOUND");
        api.delete("/v1/funding-cards/" + card).bearer(user.token()).send();
        assertThat(code(topUp(card, 100, UUID.randomUUID().toString()))).isEqualTo("NOT_FOUND");

        String key = UUID.randomUUID().toString();
        String other = link("5555555555554444");
        HttpResponse<String> first = topUp(other, 100, key);
        HttpResponse<String> again = topUp(other, 100, key);
        assertThat(ApiClient.json(again).get("id").asString())
                .isEqualTo(ApiClient.json(first).get("id").asString());
        assertThat(code(topUp(other, 200, key))).isEqualTo("IDEMPOTENCY_KEY_REUSED");
    }

    private String link(String number) {
        HttpResponse<String> response = api.post("/v1/funding-cards")
                .bearer(user.token())
                .idempotencyKey(UUID.randomUUID().toString())
                .body("""
                        {"number": "%s", "expMonth": 12, "expYear": %d, "cvv": "123"}
                        """.formatted(number, Year.now().getValue() + 1))
                .send();
        assertThat(response.statusCode()).isEqualTo(201);
        return ApiClient.json(response).get("id").asString();
    }

    private HttpResponse<String> topUp(String cardId, long amountMinor, String key) {
        return api.post("/v1/accounts/" + accountId + "/card-top-ups")
                .bearer(user.token())
                .idempotencyKey(key)
                .body("""
                        {"fundingCardId": "%s", "amount": {"amountMinor": %d, "currency": "EUR"}}
                        """.formatted(cardId, amountMinor))
                .send();
    }

    /** Makes the operation due now and runs the worker until it has been looked at (see WithdrawalTest). */
    private void step(String operationId) {
        UUID id = uuid(operationId);
        jdbc.update(
                "UPDATE external_operations SET next_attempt_at = now() WHERE id = ? AND next_attempt_at IS NOT NULL",
                id);
        for (int run = 0; run < 50; run++) {
            worker.runOnce();
            Boolean stillDue = jdbc.queryForObject(
                    "SELECT next_attempt_at IS NOT NULL AND next_attempt_at <= now() AND locked_until IS NULL"
                            + " FROM external_operations WHERE id = ?",
                    Boolean.class,
                    id);
            if (!Boolean.TRUE.equals(stillDue)) {
                return;
            }
        }
        throw new AssertionError("The worker never got to operation " + operationId);
    }

    private JsonNode operation(String id) {
        HttpResponse<String> response =
                api.get("/v1/operations/" + id).bearer(user.token()).send();
        assertThat(response.statusCode()).isEqualTo(200);
        return ApiClient.json(response);
    }

    private String status(String id) {
        return operation(id).get("status").asString();
    }

    private JsonNode history() {
        return ApiClient.json(api.get("/v1/accounts/" + accountId + "/transactions")
                        .bearer(user.token())
                        .send())
                .get("data");
    }

    private static String idOf(HttpResponse<String> response) {
        assertThat(response.statusCode()).isEqualTo(202);
        return ApiClient.json(response).get("id").asString();
    }

    private static String code(HttpResponse<String> response) {
        return ApiClient.json(response).get("code").asString();
    }

    private static UUID uuid(String operationId) {
        return uuid(operationId, PublicId.OPERATION);
    }

    private static UUID uuid(String publicId, String prefix) {
        return PublicId.decode(prefix, publicId).orElseThrow();
    }
}
