package dev.fourparty.neobank.authorization;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.neobank.ApiClient;
import dev.fourparty.neobank.IntegrationTest;
import dev.fourparty.neobank.TestUsers;
import dev.fourparty.neobank.ledger.LedgerInvariants;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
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
 * The issuer side of card authorization (N4 design; ADRs 0019–0021), through the network's interface.
 * Every response is checked against contracts/network/v1/issuer.yaml.
 */
@IntegrationTest
class AuthorizationTest {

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
    String cardId;
    Revealed card;

    record Revealed(String pan, int expMonth, int expYear, String cvv) {}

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
        card = new Revealed(
                details.get("number").asString(),
                details.get("expMonth").asInt(),
                details.get("expYear").asInt(),
                details.get("cvv").asString());
    }

    @AfterEach
    void moneyStillAddsUp() {
        assertThat(invariants.balancesNotMatchingEntries()).isEmpty();
        assertThat(invariants.unbalancedTransactions()).isEmpty();
        assertThat(invariants.negativeCustomerBalances()).isEmpty();
        assertThat(invariants.cardHoldsDifference("EUR")).isZero();
        assertThat(invariants.authorizationsNotMatchingLedger()).isEmpty();
    }

    @Test
    void inTheSandboxAnAmountEndingIn13IsApprovedButAnsweredLate() {
        long started = System.nanoTime();
        JsonNode answer = authorize(message(1_013).build());

        assertThat(answer.get("responseCode").asString()).isEqualTo("00");
        assertThat(java.time.Duration.ofNanos(System.nanoTime() - started))
                .isGreaterThanOrEqualTo(java.time.Duration.ofMillis(300));
        assertThat(balance()).isEqualTo(10_000 - 1_013); // the hold was committed before the late answer
    }

    @Test
    void approvesHoldsTheMoneyAndShowsAPendingPayment() {
        JsonNode answer = authorize(message(350).build());

        assertThat(answer.get("responseCode").asString()).isEqualTo("00");
        assertThat(answer.get("authorizationCode").asString()).matches("[0-9A-Z]{6}");
        assertThat(balance()).isEqualTo(10_000 - 350);

        JsonNode payment = latestTransaction();
        assertThat(payment.get("type").asString()).isEqualTo("CARD_PAYMENT");
        assertThat(payment.get("description").asString()).isEqualTo("Coffee Corner");
        assertThat(payment.get("direction").asString()).isEqualTo("DEBIT");
        assertThat(payment.get("cardPayment").get("status").asString()).isEqualTo("PENDING");
        assertThat(payment.get("cardPayment").get("cardId").asString()).isEqualTo(cardId);
        assertThat(payment.get("cardPayment").get("last4").asString())
                .isEqualTo(card.pan().substring(12));
    }

    @Test
    void aResentMessageGetsTheSameAnswerAndNoSecondHold() {
        Message message = message(500).build();
        JsonNode first = authorize(message);
        JsonNode again = authorize(message);

        assertThat(again.get("authorizationCode").asString())
                .isEqualTo(first.get("authorizationCode").asString());
        assertThat(balance()).isEqualTo(9_500);
        // Same id, different content: a duplicate transmission, nothing stored or held.
        assertThat(code(message(501).messageId(message.messageId()).build())).isEqualTo("94");
        assertThat(balance()).isEqualTo(9_500);
    }

    @Test
    void aTokenizedOnlinePaymentNeedsNoSecurityCode() {
        String tokenized = tokenized(message(250).ecommerce(null).build());

        assertThat(code(message(250).ecommerce(null).build())).isEqualTo("82");
        assertThat(authorize(tokenized).get("responseCode").asString()).isEqualTo("00");
        // A wrong code still declines, token or not: the network vouches for the acquirer, not the code.
        String wrong = tokenized(
                message(250).ecommerce("000".equals(card.cvv()) ? "111" : "000").build());
        assertThat(authorize(wrong).get("responseCode").asString()).isEqualTo("82");
        // The flag is part of the message: the same id resent without it is a different message.
        assertThat(authorize(tokenized).get("responseCode").asString()).isEqualTo("00");
        assertThat(authorize(tokenized.replace("\"tokenized\": true, ", ""))
                        .get("responseCode")
                        .asString())
                .isEqualTo("94");
    }

    private static String tokenized(Message message) {
        return message.json().replace("\"entryMode\"", "\"tokenized\": true, \"entryMode\"");
    }

    @Test
    void declinesWithTheCodeOfTheFirstFailingCheck() {
        assertThat(code(message(100).pan("4895370000000000").build())).isEqualTo("14");
        assertThat(code(message(100).expYear(card.expYear() + 1).build())).isEqualTo("14");
        assertThat(code(message(100)
                        .ecommerce("000".equals(card.cvv()) ? "111" : "000")
                        .build()))
                .isEqualTo("82");
        assertThat(code(message(100).ecommerce(null).build())).isEqualTo("82");
        assertThat(code(message(100).currency("USD").build())).isEqualTo("57");
        assertThat(code(message(100_001).build())).isEqualTo("61");

        patch("{\"blockedCategories\": [\"GAMBLING\", \"ONLINE\"]}");
        assertThat(code(message(100).mcc("7995").build())).isEqualTo("57");
        assertThat(code(message(100).ecommerce(card.cvv()).build())).isEqualTo("57");
        assertThat(code(message(100).mcc("5812").build())).isEqualTo("00");

        patch("{\"status\": \"FROZEN\"}");
        assertThat(code(message(100).build())).isEqualTo("62");
        patch("{\"status\": \"ACTIVE\"}");

        assertThat(code(message(9_901).build())).isEqualTo("51");
        assertThat(balance()).isEqualTo(9_900);

        api.delete("/v1/cards/" + cardId).bearer(user.token()).send();
        assertThat(code(message(100).build())).isEqualTo("05");
        // Every message is stored with its answer, declines included.
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM card_authorizations WHERE card_id = ? AND status = 'DECLINED'",
                        Long.class,
                        UUID.fromString(jdbc.queryForObject(
                                "SELECT id::text FROM cards WHERE last4 = ? AND user_id = ?",
                                String.class,
                                card.pan().substring(12),
                                user.id()))))
                .isEqualTo(10);
    }

    @Test
    void anInsufficientFundsDeclineIsStoredAndReplayed() {
        Message message = message(20_000).build();
        assertThat(code(message)).isEqualTo("51");
        TestUsers.topUp(api, user, accountId, 50_000, UUID.randomUUID().toString());
        // The network resending it gets the stored answer, not a fresh decision.
        assertThat(code(message)).isEqualTo("51");
    }

    @Test
    void theDailyLimitCountsTodaysApprovedPayments() {
        TestUsers.topUp(api, user, accountId, 500_000, UUID.randomUUID().toString());
        patch("{\"limits\": {\"perPaymentMinor\": 3000, \"dailyMinor\": 5000}}");

        assertThat(code(message(3_000).build())).isEqualTo("00");
        assertThat(code(message(2_000).build())).isEqualTo("00");
        assertThat(code(message(1).build())).isEqualTo("61");
    }

    @Test
    void aReversalReleasesTheHoldOnceAndShowsAsReleased() {
        Message message = message(1_200).build();
        authorize(message);
        assertThat(balance()).isEqualTo(8_800);

        assertThat(reverse(message.messageId()).get("responseCode").asString()).isEqualTo("00");
        assertThat(reverse(message.messageId()).get("responseCode").asString()).isEqualTo("00");
        assertThat(balance()).isEqualTo(10_000);

        JsonNode release = latestTransaction();
        assertThat(release.get("type").asString()).isEqualTo("CARD_PAYMENT_REVERSAL");
        assertThat(release.get("description").asString()).isEqualTo("Released: Coffee Corner");
        assertThat(release.get("cardPayment").get("status").asString()).isEqualTo("RELEASED");
        // A released payment no longer counts towards the daily limit.
        patch("{\"limits\": {\"perPaymentMinor\": 1200, \"dailyMinor\": 1200}}");
        assertThat(code(message(1_200).build())).isEqualTo("00");
    }

    @Test
    void aReversalBeforeItsAuthorizationMakesItDecline() {
        Message message = message(700).build();
        reverse(message.messageId());

        assertThat(code(message)).isEqualTo("05");
        assertThat(balance()).isEqualTo(10_000);
    }

    @Test
    void aUserWithAPendingPaymentCantCloseUntilItIsReleased() {
        Message message = message(10_000).build();
        assertThat(code(message)).isEqualTo("00");
        assertThat(balance()).isZero();

        HttpResponse<String> close = api.post("/v1/users/me/close")
                .bearer(user.token())
                .idempotencyKey(UUID.randomUUID().toString())
                .send();
        assertThat(close.statusCode()).isEqualTo(409);
        assertThat(ApiClient.json(close).get("code").asString()).isEqualTo("OPERATIONS_IN_PROGRESS");

        reverse(message.messageId());
        assertThat(balance()).isEqualTo(10_000);
    }

    @Test
    void concurrentPaymentsNeverSpendTheSameMoneyTwice() throws Exception {
        List<CompletableFuture<String>> futures = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            Message message = message(3_000).build();
            futures.add(CompletableFuture.supplyAsync(() -> code(message)));
        }
        long approved = 0;
        for (CompletableFuture<String> future : futures) {
            String code = future.get();
            assertThat(code).isIn("00", "51");
            approved += code.equals("00") ? 1 : 0;
        }
        assertThat(approved).isEqualTo(3);
        assertThat(balance()).isEqualTo(1_000);
    }

    @Test
    void theSameMessageArrivingTwiceAtOnceHoldsOnce() throws Exception {
        for (int round = 0; round < 5; round++) {
            Message message = message(100).build();
            var first = CompletableFuture.supplyAsync(() -> authorize(message));
            var second = CompletableFuture.supplyAsync(() -> authorize(message));
            assertThat(first.get().get("authorizationCode").asString())
                    .isEqualTo(second.get().get("authorizationCode").asString());
        }
        assertThat(balance()).isEqualTo(10_000 - 5 * 100);
    }

    @Test
    void anAuthorizationRacingItsReversalNeverLeavesMoneyHeld() throws Exception {
        for (int round = 0; round < 10; round++) {
            Message message = message(100).build();
            var authorization = CompletableFuture.supplyAsync(() -> code(message));
            var reversal = CompletableFuture.supplyAsync(() -> reverse(message.messageId()));
            reversal.get();
            assertThat(authorization.get()).isIn("00", "05");
        }
        // Whichever came first, every hold was released (the invariants check the ledger after).
        assertThat(balance()).isEqualTo(10_000);
    }

    @Test
    void onlyTheNetworkMayCall() {
        HttpResponse<String> none = api.post("/network/v1/authorizations")
                .against(ApiClient.NETWORK)
                .body(message(100).build().json())
                .send();
        HttpResponse<String> wrong = api.post("/network/v1/authorizations")
                .against(ApiClient.NETWORK)
                .bearer(user.token())
                .body(message(100).build().json())
                .send();
        assertThat(none.statusCode()).isEqualTo(401);
        assertThat(wrong.statusCode()).isEqualTo(401);
        assertThat(balance()).isEqualTo(10_000);
    }

    @Test
    void aMalformedMessageIsA400() {
        HttpResponse<String> response = api.post("/network/v1/authorizations")
                .against(ApiClient.NETWORK)
                .bearer(NETWORK_KEY)
                .body("{\"messageId\": \"x\"}")
                .send();
        assertThat(response.statusCode()).isEqualTo(400);
    }

    // --- Helpers.

    record Message(
            String messageId,
            String pan,
            int expMonth,
            int expYear,
            String cvv,
            long amountMinor,
            String currency,
            String entryMode,
            String mcc) {

        String json() {
            return """
                    {"messageId": "%s", "stan": "%06d", "rrn": "%012d", "acquirerId": "acq-test",
                     "pan": "%s", "expMonth": %d, "expYear": %d, %s
                     "amount": {"amountMinor": %d, "currency": "%s"}, "entryMode": "%s",
                     "merchant": {"name": "Coffee Corner", "mcc": "%s", "city": "Lisboa", "country": "PT"},
                     "transmittedAt": "2026-12-06T10:00:00Z"}
                    """.formatted(
                            messageId,
                            Math.abs(messageId.hashCode()) % 1_000_000,
                            Math.abs(messageId.hashCode()),
                            pan,
                            expMonth,
                            expYear,
                            cvv == null ? "" : "\"cvv\": \"" + cvv + "\",",
                            amountMinor,
                            currency,
                            entryMode,
                            mcc);
        }
    }

    final class MessageBuilder {
        private String messageId = "msg-" + UUID.randomUUID();
        private String pan = card.pan();
        private int expYear = card.expYear();
        private String cvv;
        private final long amountMinor;
        private String currency = "EUR";
        private String entryMode = "CONTACTLESS";
        private String mcc = "5814";

        MessageBuilder(long amountMinor) {
            this.amountMinor = amountMinor;
        }

        MessageBuilder messageId(String id) {
            this.messageId = id;
            return this;
        }

        MessageBuilder pan(String value) {
            this.pan = value;
            return this;
        }

        MessageBuilder expYear(int value) {
            this.expYear = value;
            return this;
        }

        MessageBuilder ecommerce(String securityCode) {
            this.entryMode = "ECOMMERCE";
            this.cvv = securityCode;
            return this;
        }

        MessageBuilder currency(String value) {
            this.currency = value;
            return this;
        }

        MessageBuilder mcc(String value) {
            this.mcc = value;
            return this;
        }

        Message build() {
            return new Message(messageId, pan, card.expMonth(), expYear, cvv, amountMinor, currency, entryMode, mcc);
        }
    }

    private MessageBuilder message(long amountMinor) {
        return new MessageBuilder(amountMinor);
    }

    private JsonNode authorize(Message message) {
        return authorize(message.json());
    }

    private JsonNode authorize(String json) {
        HttpResponse<String> response = api.post("/network/v1/authorizations")
                .against(ApiClient.NETWORK)
                .bearer(NETWORK_KEY)
                .body(json)
                .send();
        assertThat(response.statusCode()).isEqualTo(200);
        return ApiClient.json(response);
    }

    private String code(Message message) {
        return authorize(message).get("responseCode").asString();
    }

    private JsonNode reverse(String originalMessageId) {
        HttpResponse<String> response = api.post("/network/v1/reversals")
                .against(ApiClient.NETWORK)
                .bearer(NETWORK_KEY)
                .body("""
                        {"messageId": "rev-%s", "originalMessageId": "%s", "reason": "TIMEOUT",
                         "transmittedAt": "2026-12-06T10:00:05Z"}
                        """.formatted(UUID.randomUUID(), originalMessageId))
                .send();
        assertThat(response.statusCode()).isEqualTo(200);
        return ApiClient.json(response);
    }

    private void patch(String body) {
        assertThat(api.patch("/v1/cards/" + cardId)
                        .bearer(user.token())
                        .body(body)
                        .send()
                        .statusCode())
                .isEqualTo(200);
    }

    private long balance() {
        return TestUsers.balance(api, user, accountId);
    }

    private JsonNode latestTransaction() {
        return ApiClient.json(api.get("/v1/accounts/" + accountId + "/transactions")
                        .bearer(user.token())
                        .send())
                .get("data")
                .get(0);
    }
}
