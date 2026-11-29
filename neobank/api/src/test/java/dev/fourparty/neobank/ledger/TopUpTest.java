package dev.fourparty.neobank.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.neobank.ApiClient;
import dev.fourparty.neobank.IntegrationTest;
import dev.fourparty.neobank.TestUsers;
import dev.fourparty.neobank.web.PublicId;
import java.net.http.HttpResponse;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;

/** {@code POST /v1/accounts/{id}/top-ups}: every rule and error path, each response checked against the spec. */
@IntegrationTest
class TopUpTest {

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

    @BeforeEach
    void setUp() {
        api = new ApiClient(port);
        user = users.active(api);
        accountId = TestUsers.mainAccountId(api, user);
    }

    @Test
    void creditsTheAccountAndBooksBothSides() {
        HttpResponse<String> response =
                TestUsers.topUp(api, user, accountId, 2_500, UUID.randomUUID().toString());

        assertThat(response.statusCode()).isEqualTo(201);
        JsonNode transaction = ApiClient.json(response);
        assertThat(transaction.get("id").asString()).startsWith("txn_");
        assertThat(transaction.get("type").asString()).isEqualTo("TOP_UP");
        assertThat(transaction.get("amount").get("amountMinor").asLong()).isEqualTo(2_500);
        assertThat(transaction.get("direction").asString()).isEqualTo("CREDIT");
        assertThat(TestUsers.balance(api, user, accountId)).isEqualTo(2_500);

        // Double entry: the funding account moved by exactly the opposite amount, in the same transaction.
        UUID txn = PublicId.decode(PublicId.TRANSACTION, transaction.get("id").asString())
                .orElseThrow();
        Long sum = jdbc.queryForObject(
                "SELECT sum(amount_minor) FROM ledger_entries WHERE transaction_id = ?", Long.class, txn);
        Integer entries =
                jdbc.queryForObject("SELECT count(*) FROM ledger_entries WHERE transaction_id = ?", Integer.class, txn);
        assertThat(sum).isZero();
        assertThat(entries).isEqualTo(2);
        assertThat(invariants.balancesNotMatchingEntries()).isEmpty();
    }

    @Test
    void acceptsTheLimitsAndRefusesBeyondThem() {
        assertThat(TestUsers.topUp(api, user, accountId, 1, UUID.randomUUID().toString())
                        .statusCode())
                .isEqualTo(201);
        assertThat(TestUsers.topUp(
                                api,
                                user,
                                accountId,
                                1_000_000,
                                UUID.randomUUID().toString())
                        .statusCode())
                .isEqualTo(201);

        for (long amount : new long[] {0, -100, 1_000_001}) {
            HttpResponse<String> response = TestUsers.topUp(
                    api, user, accountId, amount, UUID.randomUUID().toString());
            assertThat(response.statusCode()).as("amount %d", amount).isEqualTo(422);
            assertThat(ApiClient.json(response).get("code").asString()).isEqualTo("AMOUNT_OUT_OF_RANGE");
        }
        assertThat(TestUsers.balance(api, user, accountId)).isEqualTo(1_000_001);
    }

    @Test
    void refusesAnotherCurrency() {
        HttpResponse<String> response = api.post("/v1/accounts/" + accountId + "/top-ups")
                .bearer(user.token())
                .idempotencyKey(UUID.randomUUID().toString())
                .body("{\"amount\": {\"amountMinor\": 100, \"currency\": \"USD\"}}")
                .send();

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(ApiClient.json(response).get("code").asString()).isEqualTo("CURRENCY_MISMATCH");
    }

    @Test
    void refusesADecimalAmount() {
        HttpResponse<String> response = api.post("/v1/accounts/" + accountId + "/top-ups")
                .bearer(user.token())
                .idempotencyKey(UUID.randomUUID().toString())
                .body("{\"amount\": {\"amountMinor\": 10.5, \"currency\": \"EUR\"}}")
                .send();

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(TestUsers.balance(api, user, accountId)).isZero();
    }

    @Test
    void replaysARetryWithoutMovingMoneyTwice() {
        String key = UUID.randomUUID().toString();

        HttpResponse<String> first = TestUsers.topUp(api, user, accountId, 700, key);
        HttpResponse<String> retry = TestUsers.topUp(api, user, accountId, 700, key);

        assertThat(retry.statusCode()).isEqualTo(201);
        assertThat(retry.headers().firstValue("Idempotent-Replayed")).hasValue("true");
        assertThat(ApiClient.json(retry).get("id"))
                .isEqualTo(ApiClient.json(first).get("id"));
        assertThat(TestUsers.balance(api, user, accountId)).isEqualTo(700);
    }

    @Test
    void refusesTheSameKeyForADifferentAmount() {
        String key = UUID.randomUUID().toString();
        TestUsers.topUp(api, user, accountId, 700, key);

        HttpResponse<String> reused = TestUsers.topUp(api, user, accountId, 800, key);

        assertThat(reused.statusCode()).isEqualTo(422);
        assertThat(ApiClient.json(reused).get("code").asString()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        assertThat(TestUsers.balance(api, user, accountId)).isEqualTo(700);
    }

    @Test
    void requiresAnIdempotencyKey() {
        HttpResponse<String> response = api.post("/v1/accounts/" + accountId + "/top-ups")
                .bearer(user.token())
                .body("{\"amount\": {\"amountMinor\": 100, \"currency\": \"EUR\"}}")
                .send();

        assertThat(ApiClient.json(response).get("code").asString()).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
    }

    @Test
    void cannotTopUpSomeoneElsesAccount() {
        TestUsers.CreatedUser stranger = users.active(api);

        HttpResponse<String> response =
                TestUsers.topUp(api, stranger, accountId, 100, UUID.randomUUID().toString());

        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(TestUsers.balance(api, user, accountId)).isZero();
    }

    @Test
    void aFrozenAccountRefusesMoney() {
        jdbc.update(
                "UPDATE accounts SET status = 'FROZEN' WHERE id = ?",
                PublicId.decode(PublicId.ACCOUNT, accountId).orElseThrow());

        HttpResponse<String> response =
                TestUsers.topUp(api, user, accountId, 100, UUID.randomUUID().toString());

        assertThat(response.statusCode()).isEqualTo(409);
        assertThat(ApiClient.json(response).get("code").asString()).isEqualTo("ACCOUNT_NOT_ACTIVE");
        assertThat(TestUsers.balance(api, user, accountId)).isZero();
    }

    @Test
    void aRejectedUserCannotTopUp() {
        TestUsers.CreatedUser rejected = users.rejected(api);
        // They have no account; any account id is "not theirs". The user check comes first.
        HttpResponse<String> response =
                TestUsers.topUp(api, rejected, accountId, 100, UUID.randomUUID().toString());

        assertThat(response.statusCode()).isEqualTo(409);
        assertThat(ApiClient.json(response).get("code").asString()).isEqualTo("USER_NOT_ACTIVE");
    }

    @Test
    void aRetryAfterAFailedTopUpRunsAgain() {
        // Failures aren't stored: the frozen attempt rolled back with its key, so the same key works later.
        UUID account = PublicId.decode(PublicId.ACCOUNT, accountId).orElseThrow();
        String key = UUID.randomUUID().toString();
        jdbc.update("UPDATE accounts SET status = 'FROZEN' WHERE id = ?", account);
        assertThat(TestUsers.topUp(api, user, accountId, 300, key).statusCode()).isEqualTo(409);

        jdbc.update("UPDATE accounts SET status = 'ACTIVE' WHERE id = ?", account);
        HttpResponse<String> retry = TestUsers.topUp(api, user, accountId, 300, key);

        assertThat(retry.statusCode()).isEqualTo(201);
        assertThat(retry.headers().firstValue("Idempotent-Replayed")).isEmpty();
        assertThat(TestUsers.balance(api, user, accountId)).isEqualTo(300);
    }
}
