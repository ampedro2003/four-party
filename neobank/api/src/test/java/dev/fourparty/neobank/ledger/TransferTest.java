package dev.fourparty.neobank.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.neobank.ApiClient;
import dev.fourparty.neobank.IntegrationTest;
import dev.fourparty.neobank.TestUsers;
import dev.fourparty.neobank.web.PublicId;
import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;

/**
 * {@code GET /v1/users/lookup} and {@code POST /v1/transfers}: every rule and error path, each response
 * checked against the spec.
 */
@IntegrationTest
class TransferTest {

    @LocalServerPort
    int port;

    @Autowired
    TestUsers users;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    LedgerInvariants invariants;

    ApiClient api;
    TestUsers.CreatedUser sender;
    TestUsers.CreatedUser recipient;
    String senderAccount;
    String recipientAccount;

    @BeforeEach
    void setUp() {
        api = new ApiClient(port);
        sender = users.active(api);
        recipient = users.active(api);
        senderAccount = TestUsers.mainAccountId(api, sender);
        recipientAccount = TestUsers.mainAccountId(api, recipient);
        assertThat(TestUsers.topUp(
                                api,
                                sender,
                                senderAccount,
                                10_000,
                                UUID.randomUUID().toString())
                        .statusCode())
                .isEqualTo(201);
    }

    // --- Lookup

    @Test
    void looksUpAPayableUserByEmail() {
        HttpResponse<String> response = lookUp(sender, "  " + recipient.email().toUpperCase() + " ");

        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode found = ApiClient.json(response);
        assertThat(found.get("id").asString()).isEqualTo(recipient.publicId());
        assertThat(found.get("name").asString()).isEqualTo("Ana S.");
        assertThat(response.body()).doesNotContain(recipient.email());
    }

    @Test
    void usersWhoCannotBePaidAreNotFound() {
        TestUsers.CreatedUser pending = users.pending(api);
        TestUsers.CreatedUser blocked = users.active(api);
        users.block(blocked.id());

        for (String email : new String[] {TestUsers.uniqueEmail(), pending.email(), blocked.email()}) {
            HttpResponse<String> response = lookUp(sender, email);
            assertThat(response.statusCode()).as(email).isEqualTo(404);
            assertThat(ApiClient.json(response).get("code").asString()).isEqualTo("USER_NOT_FOUND");
        }
    }

    @Test
    void lookupNeedsAnEmail() {
        HttpResponse<String> response =
                api.get("/v1/users/lookup").bearer(sender.token()).send();

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(ApiClient.json(response).get("code").asString()).isEqualTo("VALIDATION_FAILED");
    }

    @Test
    void lookupNeedsAToken() {
        HttpResponse<String> response =
                api.get("/v1/users/lookup?email=" + encode(recipient.email())).send();

        assertThat(response.statusCode()).isEqualTo(401);
    }

    // --- Transfers

    @Test
    void movesTheMoneyAndBothSidesSeeIt() {
        HttpResponse<String> response = transfer(sender, senderAccount, recipient.publicId(), 2_500, "Dinner 🍝");

        assertThat(response.statusCode()).isEqualTo(201);
        JsonNode sent = ApiClient.json(response);
        assertThat(sent.get("type").asString()).isEqualTo("TRANSFER");
        assertThat(sent.get("direction").asString()).isEqualTo("DEBIT");
        assertThat(sent.get("amount").get("amountMinor").asLong()).isEqualTo(2_500);
        assertThat(sent.get("description").asString()).isEqualTo("To Ana S.");
        assertThat(sent.get("counterparty").get("userId").asString()).isEqualTo(recipient.publicId());
        assertThat(sent.get("note").asString()).isEqualTo("Dinner 🍝");

        assertThat(TestUsers.balance(api, sender, senderAccount)).isEqualTo(7_500);
        assertThat(TestUsers.balance(api, recipient, recipientAccount)).isEqualTo(2_500);

        JsonNode received = ApiClient.json(api.get("/v1/accounts/" + recipientAccount + "/transactions")
                        .bearer(recipient.token())
                        .send())
                .get("data")
                .get(0);
        assertThat(received.get("id")).isEqualTo(sent.get("id"));
        assertThat(received.get("direction").asString()).isEqualTo("CREDIT");
        assertThat(received.get("description").asString()).isEqualTo("From Ana S.");
        assertThat(received.get("counterparty").get("userId").asString()).isEqualTo(sender.publicId());
        assertThat(received.get("note").asString()).isEqualTo("Dinner 🍝");

        assertThat(invariants.balancesNotMatchingEntries()).isEmpty();
        assertThat(invariants.transfersNotMatchingEntries()).isEmpty();
    }

    @Test
    void aTopUpInHistoryHasNoCounterpartyOrNote() {
        JsonNode topUp = ApiClient.json(api.get("/v1/accounts/" + senderAccount + "/transactions")
                        .bearer(sender.token())
                        .send())
                .get("data")
                .get(0);

        assertThat(topUp.has("counterparty")).isFalse();
        assertThat(topUp.has("note")).isFalse();
    }

    @Test
    void aBlankNoteIsNoNoteAndALongOneIsRefused() {
        JsonNode blank = ApiClient.json(transfer(sender, senderAccount, recipient.publicId(), 100, "   "));
        assertThat(blank.has("note")).isFalse();

        // 140 characters are fine, even when each is two UTF-16 units; 141 are not.
        assertThat(transfer(sender, senderAccount, recipient.publicId(), 100, "🍝".repeat(140))
                        .statusCode())
                .isEqualTo(201);
        HttpResponse<String> tooLong = transfer(sender, senderAccount, recipient.publicId(), 100, "a".repeat(141));
        assertThat(tooLong.statusCode()).isEqualTo(400);
        assertThat(ApiClient.json(tooLong).get("code").asString()).isEqualTo("VALIDATION_FAILED");
    }

    @Test
    void aNoteCannotContainControlCharacters() {
        HttpResponse<String> response =
                transfer(sender, senderAccount, recipient.publicId(), 100, "line\\nbreak"); // JSON "\n"

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(ApiClient.json(response).get("code").asString()).isEqualTo("VALIDATION_FAILED");
        assertThat(TestUsers.balance(api, sender, senderAccount)).isEqualTo(10_000);
    }

    @Test
    void refusesMoreThanTheBalance() {
        HttpResponse<String> response = transfer(sender, senderAccount, recipient.publicId(), 10_001, null);

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(ApiClient.json(response).get("code").asString()).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(TestUsers.balance(api, sender, senderAccount)).isEqualTo(10_000);
        assertThat(TestUsers.balance(api, recipient, recipientAccount)).isZero();
    }

    @Test
    void canSendTheWholeBalance() {
        assertThat(transfer(sender, senderAccount, recipient.publicId(), 10_000, null)
                        .statusCode())
                .isEqualTo(201);
        assertThat(TestUsers.balance(api, sender, senderAccount)).isZero();
    }

    @Test
    void refusesAmountsOutOfRange() {
        for (long amount : new long[] {0, -100, 1_000_001}) {
            HttpResponse<String> response = transfer(sender, senderAccount, recipient.publicId(), amount, null);
            assertThat(response.statusCode()).as("amount %d", amount).isEqualTo(422);
            assertThat(ApiClient.json(response).get("code").asString()).isEqualTo("AMOUNT_OUT_OF_RANGE");
        }
    }

    @Test
    void refusesSendingToYourself() {
        HttpResponse<String> response = transfer(sender, senderAccount, sender.publicId(), 100, null);

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(ApiClient.json(response).get("code").asString()).isEqualTo("CANNOT_TRANSFER_TO_SELF");
    }

    @Test
    void anUnknownRecipientIsNotFound() {
        for (String id : new String[] {PublicId.encode(PublicId.USER, UUID.randomUUID()), "usr_nonsense", "x"}) {
            HttpResponse<String> response = transfer(sender, senderAccount, id, 100, null);
            assertThat(response.statusCode()).as(id).isEqualTo(404);
            assertThat(ApiClient.json(response).get("code").asString()).isEqualTo("USER_NOT_FOUND");
        }
    }

    @Test
    void cannotSendFromSomeoneElsesAccount() {
        HttpResponse<String> response = transfer(recipient, senderAccount, sender.publicId(), 100, null);

        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(ApiClient.json(response).get("code").asString()).isEqualTo("NOT_FOUND");
        assertThat(TestUsers.balance(api, sender, senderAccount)).isEqualTo(10_000);
    }

    @Test
    void refusesAnotherCurrency() {
        HttpResponse<String> response = api.post("/v1/transfers")
                .bearer(sender.token())
                .idempotencyKey(UUID.randomUUID().toString())
                .body("""
                        {"fromAccountId": "%s", "toUserId": "%s", "amount": {"amountMinor": 100, "currency": "USD"}}
                        """.formatted(senderAccount, recipient.publicId()))
                .send();

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(ApiClient.json(response).get("code").asString()).isEqualTo("CURRENCY_MISMATCH");
    }

    @Test
    void aBlockedRecipientCannotReceive() {
        users.block(recipient.id());

        HttpResponse<String> response = transfer(sender, senderAccount, recipient.publicId(), 100, null);

        assertThat(response.statusCode()).isEqualTo(409);
        assertThat(ApiClient.json(response).get("code").asString()).isEqualTo("USER_NOT_ACTIVE");
        assertThat(TestUsers.balance(api, sender, senderAccount)).isEqualTo(10_000);
    }

    @Test
    void aPendingRecipientCannotReceive() {
        TestUsers.CreatedUser pending = users.pending(api);

        HttpResponse<String> response = transfer(sender, senderAccount, pending.publicId(), 100, null);

        assertThat(response.statusCode()).isEqualTo(409);
        assertThat(ApiClient.json(response).get("code").asString()).isEqualTo("USER_NOT_ACTIVE");
    }

    @Test
    void aFrozenAccountOnEitherSideStopsTheTransferAndMovesNothing() {
        for (String frozen : new String[] {senderAccount, recipientAccount}) {
            UUID account = PublicId.decode(PublicId.ACCOUNT, frozen).orElseThrow();
            jdbc.update("UPDATE accounts SET status = 'FROZEN' WHERE id = ?", account);

            HttpResponse<String> response = transfer(sender, senderAccount, recipient.publicId(), 100, null);

            assertThat(response.statusCode()).isEqualTo(409);
            assertThat(ApiClient.json(response).get("code").asString()).isEqualTo("ACCOUNT_NOT_ACTIVE");
            jdbc.update("UPDATE accounts SET status = 'ACTIVE' WHERE id = ?", account);
        }
        assertThat(TestUsers.balance(api, sender, senderAccount)).isEqualTo(10_000);
        assertThat(TestUsers.balance(api, recipient, recipientAccount)).isZero();
    }

    @Test
    void replaysARetryWithoutMovingMoneyTwice() {
        String key = UUID.randomUUID().toString();

        HttpResponse<String> first = transfer(sender, senderAccount, recipient.publicId(), 700, "hi", key);
        HttpResponse<String> retry = transfer(sender, senderAccount, recipient.publicId(), 700, "hi", key);

        assertThat(retry.statusCode()).isEqualTo(201);
        assertThat(retry.headers().firstValue("Idempotent-Replayed")).hasValue("true");
        assertThat(ApiClient.json(retry).get("id"))
                .isEqualTo(ApiClient.json(first).get("id"));
        assertThat(TestUsers.balance(api, recipient, recipientAccount)).isEqualTo(700);
    }

    @Test
    void refusesTheSameKeyForADifferentTransfer() {
        String key = UUID.randomUUID().toString();
        transfer(sender, senderAccount, recipient.publicId(), 700, "hi", key);

        HttpResponse<String> reused = transfer(sender, senderAccount, recipient.publicId(), 700, "other note", key);

        assertThat(reused.statusCode()).isEqualTo(422);
        assertThat(ApiClient.json(reused).get("code").asString()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        assertThat(TestUsers.balance(api, recipient, recipientAccount)).isEqualTo(700);
    }

    @Test
    void requiresAnIdempotencyKey() {
        HttpResponse<String> response = api.post("/v1/transfers")
                .bearer(sender.token())
                .body(body(senderAccount, recipient.publicId(), 100, null))
                .send();

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(ApiClient.json(response).get("code").asString()).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
    }

    @Test
    void aRecipientWithMoneyCannotCloseAndOneWhoClosedCannotReceive() {
        transfer(sender, senderAccount, recipient.publicId(), 100, null);
        HttpResponse<String> close = api.post("/v1/users/me/close")
                .bearer(recipient.token())
                .idempotencyKey(UUID.randomUUID().toString())
                .send();
        assertThat(ApiClient.json(close).get("code").asString()).isEqualTo("BALANCE_NOT_ZERO");

        TestUsers.CreatedUser empty = users.active(api);
        assertThat(api.post("/v1/users/me/close")
                        .bearer(empty.token())
                        .idempotencyKey(UUID.randomUUID().toString())
                        .send()
                        .statusCode())
                .isEqualTo(200);
        HttpResponse<String> toClosed = transfer(sender, senderAccount, empty.publicId(), 100, null);
        assertThat(toClosed.statusCode()).isEqualTo(409);
        assertThat(ApiClient.json(toClosed).get("code").asString()).isEqualTo("USER_NOT_ACTIVE");
    }

    // --- Helpers

    private HttpResponse<String> lookUp(TestUsers.CreatedUser caller, String email) {
        return api.get("/v1/users/lookup?email=" + encode(email))
                .bearer(caller.token())
                .send();
    }

    private HttpResponse<String> transfer(
            TestUsers.CreatedUser caller, String fromAccount, String toUser, long amountMinor, String note) {
        return transfer(
                caller,
                fromAccount,
                toUser,
                amountMinor,
                note,
                UUID.randomUUID().toString());
    }

    private HttpResponse<String> transfer(
            TestUsers.CreatedUser caller,
            String fromAccount,
            String toUser,
            long amountMinor,
            String note,
            String key) {
        return api.post("/v1/transfers")
                .bearer(caller.token())
                .idempotencyKey(key)
                .body(body(fromAccount, toUser, amountMinor, note))
                .send();
    }

    static String body(String fromAccount, String toUser, long amountMinor, String note) {
        String notePart = note == null ? "" : ", \"note\": \"" + note + "\"";
        return """
                {"fromAccountId": "%s", "toUserId": "%s", "amount": {"amountMinor": %d, "currency": "EUR"}%s}
                """.formatted(fromAccount, toUser, amountMinor, notePart);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
