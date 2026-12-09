package dev.fourparty.neobank.investing;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.neobank.ApiClient;
import dev.fourparty.neobank.IntegrationTest;
import dev.fourparty.neobank.TestUsers;
import dev.fourparty.neobank.ledger.LedgerInvariants;
import dev.fourparty.neobank.web.PublicId;
import java.math.BigDecimal;
import java.math.RoundingMode;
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
 * N8 (ADR 0041): assets at mocked prices, quotes, orders and holdings. Every response is checked
 * against the spec; every test ends with the ledger's invariants and the units ledger's: each holding
 * is exactly its executed buys less its executed sells, and no price is on the customer's side of the
 * mid.
 */
@IntegrationTest
class InvestingTest {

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
    String eur;

    @BeforeEach
    void setUp() {
        api = new ApiClient(port);
        user = users.active(api);
        eur = TestUsers.mainAccountId(api, user);
        assertThat(TestUsers.topUp(api, user, eur, 10_000, UUID.randomUUID().toString())
                        .statusCode())
                .isEqualTo(201);
    }

    @AfterEach
    void ledgersStillHold() {
        assertThat(invariants.unbalancedTransactions()).isEmpty();
        assertThat(invariants.balancesNotMatchingEntries()).isEmpty();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM holdings h
                WHERE h.quantity <> (SELECT coalesce(sum(CASE WHEN q.side = 'BUY' THEN q.quantity ELSE -q.quantity END), 0)
                                     FROM investment_quotes q
                                     WHERE q.user_id = h.user_id AND q.asset = h.asset AND q.executed_at IS NOT NULL)
                """, Long.class)).isZero();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM investment_quotes
                WHERE (side = 'BUY' AND price < mid_price) OR (side = 'SELL' AND price > mid_price)
                """, Long.class)).isZero();
    }

    @Test
    void theAssetsHaveMidPricesInEuros() {
        JsonNode assets =
                ApiClient.json(api.get("/v1/assets").bearer(user.token()).send());

        assertThat(assets.get("data")).hasSize(7);
        JsonNode btc = assets.get("data").get(0);
        assertThat(btc.get("code").asString()).isEqualTo("BTC");
        assertThat(btc.get("kind").asString()).isEqualTo("CRYPTO");
        assertThat(btc.get("quantityDecimals").asInt()).isEqualTo(8);
        assertThat(new BigDecimal(btc.get("price").asString()))
                .isBetween(new BigDecimal("55000"), new BigDecimal("65000"));
    }

    @Test
    void buyingAndSellingMoveExactlyTheQuotedAmountsAndUnits() {
        long custodyBefore = custody();
        JsonNode buy = quote("BTC", "BUY", 2_000L, null);
        BigDecimal quantity = new BigDecimal(buy.get("quantity").asString());
        BigDecimal price = new BigDecimal(buy.get("price").asString());
        long paid = buy.get("amount").get("amountMinor").asLong();
        // Units rounded down, euros up: never more than asked, never less than the units cost.
        assertThat(paid).isLessThanOrEqualTo(2_000);
        assertThat(paid).isEqualTo(cents(quantity.multiply(price), RoundingMode.UP));
        assertThat(price).isGreaterThan(new BigDecimal(buy.get("midPrice").asString()));

        HttpResponse<String> bought =
                order(buy.get("id").asString(), UUID.randomUUID().toString());
        assertThat(bought.statusCode()).as(bought.body()).isEqualTo(201);
        assertThat(ApiClient.json(bought).get("transactionId").asString()).startsWith("txn_");
        assertThat(TestUsers.balance(api, user, eur)).isEqualTo(10_000 - paid);
        assertThat(custody() - custodyBefore).isEqualTo(paid);
        JsonNode held = ApiClient.json(
                        api.get("/v1/holdings").bearer(user.token()).send())
                .get("data");
        assertThat(held).hasSize(1);
        assertThat(new BigDecimal(held.get(0).get("quantity").asString())).isEqualByComparingTo(quantity);

        JsonNode sell = quote("BTC", "SELL", null, quantity.toPlainString());
        long received = sell.get("amount").get("amountMinor").asLong();
        assertThat(received)
                .isEqualTo(
                        cents(quantity.multiply(new BigDecimal(sell.get("price").asString())), RoundingMode.DOWN));
        assertThat(received).isLessThan(paid); // the spread, both ways
        assertThat(order(sell.get("id").asString(), UUID.randomUUID().toString())
                        .statusCode())
                .isEqualTo(201);

        assertThat(TestUsers.balance(api, user, eur)).isEqualTo(10_000 - paid + received);
        assertThat(custody() - custodyBefore).isEqualTo(paid - received);
        assertThat(ApiClient.json(api.get("/v1/holdings").bearer(user.token()).send())
                        .get("data"))
                .isEmpty();
        JsonNode orders = ApiClient.json(
                        api.get("/v1/investment-orders").bearer(user.token()).send())
                .get("data");
        assertThat(orders).hasSize(2);
        assertThat(orders.get(0).get("side").asString()).isEqualTo("SELL");
        JsonNode history = ApiClient.json(api.get("/v1/accounts/" + eur + "/transactions")
                        .bearer(user.token())
                        .send())
                .get("data");
        assertThat(history.get(0).get("type").asString()).isEqualTo("INVESTMENT_SELL");
        assertThat(history.get(1).get("type").asString()).isEqualTo("INVESTMENT_BUY");
    }

    @Test
    void buyingAQuantityCostsItsPriceRoundedUp() {
        JsonNode buy = quote("XAU", "BUY", null, "0.001");
        BigDecimal cost =
                new BigDecimal("0.001").multiply(new BigDecimal(buy.get("price").asString()));

        assertThat(buy.get("amount").get("amountMinor").asLong()).isEqualTo(cents(cost, RoundingMode.UP));
        assertThat(new BigDecimal(buy.get("quantity").asString())).isEqualByComparingTo("0.001");
    }

    @Test
    void aHoldingIsSoldOnceEvenByTwoQuotes() {
        BigDecimal quantity = buy("ETH", 3_000L);
        String first =
                quote("ETH", "SELL", null, quantity.toPlainString()).get("id").asString();
        String second =
                quote("ETH", "SELL", null, quantity.toPlainString()).get("id").asString();

        assertThat(order(first, UUID.randomUUID().toString()).statusCode()).isEqualTo(201);
        long balance = TestUsers.balance(api, user, eur);
        assertProblem(order(second, UUID.randomUUID().toString()), 422, "INSUFFICIENT_HOLDINGS");
        assertThat(TestUsers.balance(api, user, eur)).isEqualTo(balance);
        assertProblem(quoteResponse("ETH", "SELL", null, "0.1"), 422, "INSUFFICIENT_HOLDINGS");
    }

    @Test
    void twoSellsOfOneHoldingAtOnceTakeItOnce() throws Exception {
        BigDecimal quantity = buy("ETH", 3_000L);
        List<String> quotes = List.of(
                quote("ETH", "SELL", null, quantity.toPlainString()).get("id").asString(),
                quote("ETH", "SELL", null, quantity.toPlainString()).get("id").asString());
        long before = TestUsers.balance(api, user, eur);

        List<CompletableFuture<HttpResponse<String>>> runs = new ArrayList<>();
        for (String id : quotes) {
            runs.add(CompletableFuture.supplyAsync(
                    () -> order(id, UUID.randomUUID().toString())));
        }
        List<Integer> statuses = new ArrayList<>();
        long received = 0;
        for (CompletableFuture<HttpResponse<String>> run : runs) {
            HttpResponse<String> response = run.get();
            statuses.add(response.statusCode());
            if (response.statusCode() == 201) {
                received = ApiClient.json(response)
                        .get("amount")
                        .get("amountMinor")
                        .asLong();
            }
        }

        assertThat(statuses).containsExactlyInAnyOrder(201, 422);
        assertThat(TestUsers.balance(api, user, eur)).isEqualTo(before + received);
    }

    @Test
    void aSaleUnderTheMinimumIsOnlyEverTheWholeHolding() {
        BigDecimal quantity = buy("BTC", 2_000L);
        BigDecimal dust = new BigDecimal("0.00000001");
        order(
                quote("BTC", "SELL", null, quantity.subtract(dust).toPlainString())
                        .get("id")
                        .asString(),
                UUID.randomUUID().toString());
        String sweep =
                quote("BTC", "SELL", null, dust.toPlainString()).get("id").asString();
        BigDecimal more = buy("BTC", 2_000L);
        long balance = TestUsers.balance(api, user, eur);

        // The holding grew after the quote: the sale would now leave some behind, under the minimum.
        assertProblem(order(sweep, UUID.randomUUID().toString()), 409, "QUOTE_EXPIRED");
        JsonNode held = ApiClient.json(
                        api.get("/v1/holdings").bearer(user.token()).send())
                .get("data");
        assertThat(new BigDecimal(held.get(0).get("quantity").asString())).isEqualByComparingTo(more.add(dust));
        assertThat(TestUsers.balance(api, user, eur)).isEqualTo(balance);
    }

    @Test
    void nothingSellsIntoAFrozenAccount() {
        BigDecimal quantity = buy("XAU", 2_000L);
        String sell =
                quote("XAU", "SELL", null, quantity.toPlainString()).get("id").asString();
        UUID account = PublicId.decode(PublicId.ACCOUNT, eur).orElseThrow();
        jdbc.update("UPDATE accounts SET status = 'FROZEN' WHERE id = ?", account);
        try {
            assertProblem(order(sell, UUID.randomUUID().toString()), 409, "ACCOUNT_NOT_ACTIVE");
        } finally {
            jdbc.update("UPDATE accounts SET status = 'ACTIVE' WHERE id = ?", account);
        }
        JsonNode held = ApiClient.json(
                        api.get("/v1/holdings").bearer(user.token()).send())
                .get("data");
        assertThat(new BigDecimal(held.get(0).get("quantity").asString())).isEqualByComparingTo(quantity);
    }

    @Test
    void aQuoteIsExecutedOnceAndARetryGetsTheSameAnswer() throws Exception {
        String id = quote("AAPL", "BUY", 1_500L, null).get("id").asString();
        String key = UUID.randomUUID().toString();

        HttpResponse<String> first = order(id, key);
        HttpResponse<String> retry = order(id, key);
        assertThat(first.statusCode()).isEqualTo(201);
        assertThat(ApiClient.json(retry)).isEqualTo(ApiClient.json(first));
        assertProblem(order(id, UUID.randomUUID().toString()), 409, "QUOTE_ALREADY_USED");

        String racing = quote("MSFT", "BUY", 1_500L, null).get("id").asString();
        List<CompletableFuture<Integer>> runs = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            runs.add(CompletableFuture.supplyAsync(
                    () -> order(racing, UUID.randomUUID().toString()).statusCode()));
        }
        List<Integer> statuses = new ArrayList<>();
        for (CompletableFuture<Integer> run : runs) {
            statuses.add(run.get());
        }
        assertThat(statuses).containsOnlyOnce(201).containsOnly(201, 409);
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM investment_quotes WHERE user_id = ? AND executed_at IS NOT NULL",
                        Long.class,
                        user.id()))
                .isEqualTo(2);
    }

    @Test
    void anExpiredQuoteOrMissingMoneyMovesNothing() {
        String expired = quote("NVDA", "BUY", 1_000L, null).get("id").asString();
        jdbc.update(
                "UPDATE investment_quotes SET expires_at = now() - interval '1 second' WHERE id = ?",
                PublicId.decode(PublicId.INVESTMENT_QUOTE, expired).orElseThrow());
        assertProblem(order(expired, UUID.randomUUID().toString()), 409, "QUOTE_EXPIRED");

        String tooDear = quote("NVDA", "BUY", 20_000L, null).get("id").asString(); // €200, they have €100
        assertProblem(order(tooDear, UUID.randomUUID().toString()), 422, "INSUFFICIENT_FUNDS");

        assertThat(TestUsers.balance(api, user, eur)).isEqualTo(10_000);
        assertThat(ApiClient.json(api.get("/v1/holdings").bearer(user.token()).send())
                        .get("data"))
                .isEmpty();
    }

    @Test
    void aWholeHoldingWorthLessThanACentSellsForNothing() {
        BigDecimal quantity = buy("BTC", 2_000L);
        BigDecimal dust = new BigDecimal("0.00000001");
        order(
                quote("BTC", "SELL", null, quantity.subtract(dust).toPlainString())
                        .get("id")
                        .asString(),
                UUID.randomUUID().toString());
        long balance = TestUsers.balance(api, user, eur);

        // Part of a holding can't go for less than €1; the whole of it can, even for nothing.
        JsonNode sweep = quote("BTC", "SELL", null, dust.toPlainString());
        assertThat(sweep.get("amount").get("amountMinor").asLong()).isZero();
        HttpResponse<String> sold =
                order(sweep.get("id").asString(), UUID.randomUUID().toString());

        assertThat(sold.statusCode()).as(sold.body()).isEqualTo(201);
        assertThat(ApiClient.json(sold).has("transactionId")).isFalse();
        assertThat(TestUsers.balance(api, user, eur)).isEqualTo(balance);
        assertThat(ApiClient.json(api.get("/v1/holdings").bearer(user.token()).send())
                        .get("data"))
                .isEmpty();
    }

    @Test
    void aUserWithInvestmentsCantClose() {
        buy("XAG", 1_000L);

        HttpResponse<String> close = api.post("/v1/users/me/close")
                .bearer(user.token())
                .idempotencyKey(UUID.randomUUID().toString())
                .send();

        assertProblem(close, 422, "HOLDINGS_NOT_EMPTY");
    }

    @Test
    void someoneElsesQuoteIsNotFound() {
        String id = quote("BTC", "BUY", 1_000L, null).get("id").asString();
        TestUsers.CreatedUser other = users.active(api);

        HttpResponse<String> theirs = api.post("/v1/investment-orders")
                .bearer(other.token())
                .idempotencyKey(UUID.randomUUID().toString())
                .body("{\"quoteId\": \"" + id + "\"}")
                .send();

        assertProblem(theirs, 404, "NOT_FOUND");
    }

    @Test
    void aQuoteNeedsOneAmountAKnownAssetAndALimit() {
        assertProblem(quoteResponse("BTC", "BUY", null, null), 400, "VALIDATION_FAILED");
        assertProblem(quoteResponse("BTC", "BUY", 100L, "1"), 400, "VALIDATION_FAILED");
        assertProblem(quoteResponse("BTC", "HOLD", 100L, null), 400, "VALIDATION_FAILED");
        assertProblem(quoteResponse("BTC", "BUY", 0L, null), 400, "VALIDATION_FAILED");
        assertProblem(quoteResponse("BTC", "BUY", null, "-1"), 400, "VALIDATION_FAILED");
        assertProblem(quoteResponse("DOGE", "BUY", 1_000L, null), 422, "ASSET_NOT_SUPPORTED");
        assertProblem(quoteResponse("BTC", "BUY", 50L, null), 422, "AMOUNT_OUT_OF_RANGE"); // under €1
        assertProblem(quoteResponse("BTC", "BUY", 1_000_001L, null), 422, "AMOUNT_OUT_OF_RANGE");
        assertProblem(quoteResponse("AAPL", "BUY", null, "0.0000001"), 422, "AMOUNT_OUT_OF_RANGE");
        assertProblem(quoteResponse("BTC", "BUY", 9_000_000_000_000_000_000L, null), 422, "AMOUNT_OUT_OF_RANGE");
        assertProblem(quoteResponse("XAU", "BUY", null, "9999999999"), 422, "AMOUNT_OUT_OF_RANGE");
        assertProblem(order("abc", UUID.randomUUID().toString()), 400, "VALIDATION_FAILED");
        assertThat(api.post("/v1/investment-quotes")
                        .bearer(user.token())
                        .body(quoteBody("BTC", "BUY", 1_000L, null))
                        .send()
                        .statusCode())
                .isEqualTo(400); // no Idempotency-Key
    }

    // --- Helpers

    private BigDecimal buy(String asset, long amountMinor) {
        JsonNode quote = quote(asset, "BUY", amountMinor, null);
        HttpResponse<String> bought =
                order(quote.get("id").asString(), UUID.randomUUID().toString());
        assertThat(bought.statusCode()).as(bought.body()).isEqualTo(201);
        return new BigDecimal(quote.get("quantity").asString());
    }

    private JsonNode quote(String asset, String side, Long amountMinor, String quantity) {
        HttpResponse<String> response = quoteResponse(asset, side, amountMinor, quantity);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return ApiClient.json(response);
    }

    private HttpResponse<String> quoteResponse(String asset, String side, Long amountMinor, String quantity) {
        return api.post("/v1/investment-quotes")
                .bearer(user.token())
                .idempotencyKey(UUID.randomUUID().toString())
                .body(quoteBody(asset, side, amountMinor, quantity))
                .send();
    }

    private static String quoteBody(String asset, String side, Long amountMinor, String quantity) {
        StringBuilder body = new StringBuilder("{\"asset\": \"" + asset + "\", \"side\": \"" + side + "\"");
        if (amountMinor != null) {
            body.append(", \"amountMinor\": ").append(amountMinor);
        }
        if (quantity != null) {
            body.append(", \"quantity\": \"").append(quantity).append("\"");
        }
        return body.append("}").toString();
    }

    private HttpResponse<String> order(String quoteId, String key) {
        return api.post("/v1/investment-orders")
                .bearer(user.token())
                .idempotencyKey(key)
                .body("{\"quoteId\": \"" + quoteId + "\"}")
                .send();
    }

    private long custody() {
        return jdbc.queryForObject("""
                SELECT coalesce(sum(e.amount_minor), 0) FROM ledger_entries e
                JOIN accounts a ON a.id = e.account_id WHERE a.internal_code = 'INVESTMENT_CUSTODY_EUR'
                """, Long.class);
    }

    private static long cents(BigDecimal euros, RoundingMode rounding) {
        return euros.movePointRight(2).setScale(0, rounding).longValueExact();
    }

    private static void assertProblem(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(ApiClient.json(response).get("code").asString()).isEqualTo(code);
    }
}
