package dev.fourparty.neobank.operation;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.neobank.ApiClient;
import dev.fourparty.neobank.IntegrationTest;
import dev.fourparty.neobank.TestUsers;
import dev.fourparty.neobank.ledger.LedgerInvariants;
import java.net.http.HttpResponse;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;

/** Money arriving from another bank: the sandbox plays the sender, the worker receives it. */
@IntegrationTest
class IncomingTransferTest {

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

    ApiClient api;
    TestUsers.CreatedUser user;
    String accountId;
    String iban;

    @BeforeEach
    void setUp() {
        api = new ApiClient(port);
        user = users.active(api);
        JsonNode account = ApiClient.json(
                        api.get("/v1/accounts").bearer(user.token()).send())
                .get("data")
                .get(0);
        accountId = account.get("id").asString();
        iban = account.get("iban").asString();
    }

    @AfterEach
    void moneyStillAddsUp() {
        assertThat(invariants.balancesNotMatchingEntries()).isEmpty();
        assertThat(invariants.externalBankDifference("EUR")).isZero();
    }

    @Test
    void creditsTheAccountWithThatIban() {
        HttpResponse<String> sent = send(iban, 4_200, UUID.randomUUID().toString());
        assertThat(sent.statusCode()).isEqualTo(202);
        assertThat(TestUsers.balance(api, user, accountId)).isZero(); // not until the bank delivers it

        worker.runOnce();

        assertThat(TestUsers.balance(api, user, accountId)).isEqualTo(4_200);
        JsonNode received = history().get(0);
        assertThat(received.get("type").asString()).isEqualTo("INCOMING_TRANSFER");
        assertThat(received.get("direction").asString()).isEqualTo("CREDIT");
        assertThat(received.get("description").asString()).isEqualTo("From Maria Costa");
        assertThat(received.get("operation").get("status").asString()).isEqualTo("COMPLETED");
        assertThat(fakeStatus(ApiClient.json(sent).get("reference").asString())).isEqualTo("DELIVERED");
    }

    @Test
    void theSameKeySendsOnce() {
        String key = UUID.randomUUID().toString();
        String first = ApiClient.json(send(iban, 500, key)).get("reference").asString();
        String second = ApiClient.json(send(iban, 500, key)).get("reference").asString();

        worker.runOnce();

        assertThat(second).isEqualTo(first);
        assertThat(TestUsers.balance(api, user, accountId)).isEqualTo(500);
    }

    @Test
    void neverCreditsTheSameTransferTwiceEvenIfTheBankAsksAgain() {
        String reference = ApiClient.json(send(iban, 300, UUID.randomUUID().toString()))
                .get("reference")
                .asString();
        worker.runOnce();
        // As if our acknowledgement had been lost: the bank offers the same transfer again.
        jdbc.update("UPDATE fake_bank_transfers SET status = 'SENT' WHERE id = ?::uuid", reference);

        worker.runOnce();

        assertThat(TestUsers.balance(api, user, accountId)).isEqualTo(300);
        assertThat(fakeStatus(reference)).isEqualTo("DELIVERED");
    }

    @Test
    void anAlreadyCreditedTransferIsNeverSentBackEvenIfTheAccountWasFrozenSince() {
        String reference = ApiClient.json(send(iban, 400, UUID.randomUUID().toString()))
                .get("reference")
                .asString();
        worker.runOnce();
        // Crash before the acknowledgement, then the account is frozen before the next run.
        jdbc.update("UPDATE fake_bank_transfers SET status = 'SENT' WHERE id = ?::uuid", reference);
        jdbc.update("UPDATE accounts SET status = 'FROZEN' WHERE iban = ?", iban);

        worker.runOnce();

        assertThat(fakeStatus(reference)).isEqualTo("DELIVERED"); // not returned: the customer has it
        jdbc.update("UPDATE accounts SET status = 'ACTIVE' WHERE iban = ?", iban);
        assertThat(TestUsers.balance(api, user, accountId)).isEqualTo(400);
    }

    @Test
    void anUnknownIbanGoesBackToTheSender() {
        String reference = ApiClient.json(
                        send(Ibans.settles(), 300, UUID.randomUUID().toString()))
                .get("reference")
                .asString();

        worker.runOnce();

        assertThat(fakeStatus(reference)).isEqualTo("RETURNED_TO_SENDER");
    }

    @Test
    void aFrozenAccountSendsItBack() {
        jdbc.update("UPDATE accounts SET status = 'FROZEN' WHERE iban = ?", iban);
        String reference = ApiClient.json(send(iban, 300, UUID.randomUUID().toString()))
                .get("reference")
                .asString();

        worker.runOnce();

        assertThat(fakeStatus(reference)).isEqualTo("RETURNED_TO_SENDER");
        jdbc.update("UPDATE accounts SET status = 'ACTIVE' WHERE iban = ?", iban);
        assertThat(TestUsers.balance(api, user, accountId)).isZero();
    }

    @Test
    void refusesAnInvalidIbanAndNeedsAKey() {
        assertThat(ApiClient.json(send("PT00123", 100, UUID.randomUUID().toString()))
                        .get("code")
                        .asString())
                .isEqualTo("IBAN_INVALID");
        HttpResponse<String> noKey = api.post("/v1/sandbox/incoming-transfers")
                .bearer(user.token())
                .body(body(iban, 100))
                .send();
        assertThat(ApiClient.json(noKey).get("code").asString()).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
    }

    private HttpResponse<String> send(String toIban, long amountMinor, String key) {
        return api.post("/v1/sandbox/incoming-transfers")
                .bearer(user.token())
                .idempotencyKey(key)
                .body(body(toIban, amountMinor))
                .send();
    }

    private static String body(String toIban, long amountMinor) {
        return """
                {"iban": "%s", "senderName": "Maria Costa", "amount": {"amountMinor": %d, "currency": "EUR"}}
                """.formatted(toIban, amountMinor);
    }

    private String fakeStatus(String reference) {
        return jdbc.queryForObject(
                "SELECT status FROM fake_bank_transfers WHERE id = ?::uuid", String.class, reference);
    }

    private JsonNode history() {
        return ApiClient.json(api.get("/v1/accounts/" + accountId + "/transactions")
                        .bearer(user.token())
                        .send())
                .get("data");
    }
}
