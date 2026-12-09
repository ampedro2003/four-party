package dev.fourparty.neobank.fx;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.neobank.ApiClient;
import dev.fourparty.neobank.IntegrationTest;
import dev.fourparty.neobank.TestUsers;
import dev.fourparty.neobank.ledger.LedgerInvariants;
import dev.fourparty.neobank.web.PublicId;
import java.math.BigDecimal;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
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
 * N7 (ADR 0040): accounts in other currencies, quotes and exchanges. Every response is checked against
 * the spec; every test ends with the ledger's invariants (each transaction zero per currency, cached
 * balances equal to entries).
 */
@IntegrationTest
class FxTest {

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
    void ledgerStillHolds() {
        assertThat(invariants.unbalancedTransactions()).isEmpty();
        assertThat(invariants.balancesNotMatchingEntries()).isEmpty();
        // The customer's rate is never better than the mid it came from (also a CHECK).
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fx_quotes WHERE rate > mid_rate", Long.class))
                .isZero();
    }

    @Test
    void anAccountInAnotherCurrencyOpensOnce() {
        String key = UUID.randomUUID().toString();
        HttpResponse<String> opened = open("USD", key);
        assertThat(opened.statusCode()).isEqualTo(201);
        JsonNode account = ApiClient.json(opened);
        assertThat(account.get("currency").asString()).isEqualTo("USD");
        assertThat(account.get("balance").get("amountMinor").asLong()).isZero();
        assertThat(account.has("iban")).isFalse();

        assertThat(ApiClient.json(open("USD", key))).isEqualTo(account); // a retry, replayed
        assertProblem(open("USD", UUID.randomUUID().toString()), 409, "ACCOUNT_ALREADY_OPEN");
        assertProblem(open("XAU", UUID.randomUUID().toString()), 422, "CURRENCY_NOT_SUPPORTED");
        assertThat(ApiClient.json(api.get("/v1/accounts").bearer(user.token()).send())
                        .get("data"))
                .hasSize(2);
    }

    @Test
    void theRatesListEveryCurrencyAgainstTheEuro() {
        JsonNode rates =
                ApiClient.json(api.get("/v1/fx-rates").bearer(user.token()).send());
        List<String> currencies = new ArrayList<>();
        rates.get("data").forEach(r -> currencies.add(r.get("currency").asString()));
        assertThat(currencies).containsExactlyInAnyOrder("EUR", "USD", "GBP", "CHF", "JPY");
        rates.get("data").forEach(r -> {
            if (r.get("currency").asString().equals("EUR")) {
                assertThat(new BigDecimal(r.get("perEuro").asString())).isEqualByComparingTo("1");
            }
        });
    }

    @Test
    void anExchangeMovesExactlyTheQuotedAmountsThroughTheBanksPositions() {
        String usd = accountIn("USD");
        long eurPosition = position("EUR");
        long usdPosition = position("USD");

        JsonNode quote = quote(eur, usd, 5_000L, null);
        long buy = quote.get("buy").get("amountMinor").asLong();
        BigDecimal rate = new BigDecimal(quote.get("rate").asString());
        BigDecimal mid = new BigDecimal(quote.get("midRate").asString());
        assertThat(quote.get("sell").get("amountMinor").asLong()).isEqualTo(5_000);
        assertThat(rate).isLessThan(mid);
        // €50.00 at the rate, in cents, rounded down.
        assertThat(buy)
                .isEqualTo(
                        new BigDecimal("50.00").multiply(rate).movePointRight(2).longValue());
        assertThat(Duration.between(
                        Instant.now(), Instant.parse(quote.get("expiresAt").asString())))
                .isBetween(Duration.ofSeconds(20), Duration.ofSeconds(31));

        HttpResponse<String> exchanged =
                exchange(quote.get("id").asString(), UUID.randomUUID().toString());

        assertThat(exchanged.statusCode()).isEqualTo(201);
        JsonNode txn = ApiClient.json(exchanged);
        assertThat(txn.get("type").asString()).isEqualTo("FX_EXCHANGE");
        assertThat(txn.get("direction").asString()).isEqualTo("DEBIT");
        assertThat(txn.get("amount").get("amountMinor").asLong()).isEqualTo(5_000);
        assertThat(TestUsers.balance(api, user, eur)).isEqualTo(5_000);
        assertThat(TestUsers.balance(api, user, usd)).isEqualTo(buy);
        assertThat(position("EUR") - eurPosition).isEqualTo(5_000);
        assertThat(position("USD") - usdPosition).isEqualTo(-buy);
        JsonNode usdHistory = ApiClient.json(api.get("/v1/accounts/" + usd + "/transactions")
                .bearer(user.token())
                .send());
        assertThat(usdHistory.get("data").get(0).get("type").asString()).isEqualTo("FX_EXCHANGE");
        assertThat(usdHistory.get("data").get(0).get("direction").asString()).isEqualTo("CREDIT");
    }

    @Test
    void buyingAnAmountRoundsInTheBanksFavourEvenWithoutMinorUnits() {
        String jpy = accountIn("JPY");

        JsonNode quote = quote(eur, jpy, null, 1_000L); // ¥1,000: JPY has no minor units
        long sell = quote.get("sell").get("amountMinor").asLong();
        long buy = quote.get("buy").get("amountMinor").asLong();
        BigDecimal rate = new BigDecimal(quote.get("rate").asString());

        assertThat(quote.get("buy").get("currency").asString()).isEqualTo("JPY");
        assertThat(buy).isGreaterThanOrEqualTo(1_000);
        // The cents asked for are the fewest that buy ¥1,000 at the rate; one cent less doesn't.
        assertThat(FxService.buyFor(sell, rate, "EUR", "JPY")).isEqualTo(buy);
        assertThat(FxService.buyFor(sell - 1, rate, "EUR", "JPY")).isLessThan(1_000);
        assertThat(exchange(quote.get("id").asString(), UUID.randomUUID().toString())
                        .statusCode())
                .isEqualTo(201);
        assertThat(TestUsers.balance(api, user, jpy)).isEqualTo(buy);
    }

    @Test
    void aQuoteIsExchangedOnceAndARetryGetsTheSameAnswer() {
        String gbp = accountIn("GBP");
        String id = quote(eur, gbp, 2_000L, null).get("id").asString();
        String key = UUID.randomUUID().toString();

        HttpResponse<String> first = exchange(id, key);
        HttpResponse<String> retry = exchange(id, key);

        assertThat(first.statusCode()).isEqualTo(201);
        assertThat(ApiClient.json(retry)).isEqualTo(ApiClient.json(first));
        assertProblem(exchange(id, UUID.randomUUID().toString()), 409, "QUOTE_ALREADY_USED");
        assertThat(TestUsers.balance(api, user, eur)).isEqualTo(8_000);
    }

    @Test
    void twoExchangesOfOneQuoteAtOnceMoveTheMoneyOnce() throws Exception {
        String chf = accountIn("CHF");
        String id = quote(eur, chf, 3_000L, null).get("id").asString();

        List<CompletableFuture<Integer>> racing = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            racing.add(CompletableFuture.supplyAsync(
                    () -> exchange(id, UUID.randomUUID().toString()).statusCode()));
        }
        List<Integer> statuses = new ArrayList<>();
        for (CompletableFuture<Integer> f : racing) {
            statuses.add(f.get());
        }

        assertThat(statuses).containsOnlyOnce(201).containsOnly(201, 409);
        assertThat(TestUsers.balance(api, user, eur)).isEqualTo(7_000);
    }

    @Test
    void anExpiredQuoteMovesNothing() {
        String usd = accountIn("USD");
        String id = quote(eur, usd, 1_000L, null).get("id").asString();
        jdbc.update(
                "UPDATE fx_quotes SET expires_at = now() - interval '1 second' WHERE id = ?",
                PublicId.decode(PublicId.FX_QUOTE, id).orElseThrow());

        assertProblem(exchange(id, UUID.randomUUID().toString()), 409, "QUOTE_EXPIRED");
        assertThat(TestUsers.balance(api, user, eur)).isEqualTo(10_000);
        assertThat(TestUsers.balance(api, user, usd)).isZero();
    }

    @Test
    void aQuoteForMoreThanTheBalanceCantBeExchanged() {
        String usd = accountIn("USD");
        String id = quote(eur, usd, 20_000L, null).get("id").asString();

        assertProblem(exchange(id, UUID.randomUUID().toString()), 422, "INSUFFICIENT_FUNDS");
        assertThat(TestUsers.balance(api, user, eur)).isEqualTo(10_000);
        assertThat(jdbc.queryForObject(
                        "SELECT transaction_id IS NULL FROM fx_quotes WHERE id = ?",
                        Boolean.class,
                        PublicId.decode(PublicId.FX_QUOTE, id).orElseThrow()))
                .isTrue();
    }

    @Test
    void someoneElsesAccountOrQuoteIsNotFound() {
        String usd = accountIn("USD");
        String id = quote(eur, usd, 1_000L, null).get("id").asString();
        TestUsers.CreatedUser other = users.active(api);
        String theirs = TestUsers.mainAccountId(api, other);

        assertProblem(quoteResponse(eur, theirs, 1_000L, null), 404, "NOT_FOUND");
        assertProblem(
                api.post("/v1/fx-exchanges")
                        .bearer(other.token())
                        .idempotencyKey(UUID.randomUUID().toString())
                        .body("{\"quoteId\": \"" + id + "\"}")
                        .send(),
                404,
                "NOT_FOUND");
    }

    @Test
    void aQuoteNeedsOneAmountTwoCurrenciesAndALimit() {
        String usd = accountIn("USD");

        assertProblem(quoteResponse(eur, usd, 100L, 100L), 400, "VALIDATION_FAILED");
        assertProblem(quoteResponse(eur, usd, null, null), 400, "VALIDATION_FAILED");
        assertProblem(quoteResponse(eur, eur, 100L, null), 422, "CURRENCY_MISMATCH");
        assertProblem(quoteResponse(eur, usd, 1_000_001L, null), 422, "AMOUNT_OUT_OF_RANGE");
        assertProblem(quoteResponse(eur, usd, 0L, null), 400, "VALIDATION_FAILED");
        assertProblem(quoteResponse(eur, usd, null, -5L), 400, "VALIDATION_FAILED");
        // Amounts that would overflow the arithmetic are refused, not a 500.
        String jpy = accountIn("JPY");
        assertProblem(quoteResponse(eur, jpy, 9_000_000_000_000_000_000L, null), 422, "AMOUNT_OUT_OF_RANGE");
        assertProblem(quoteResponse(eur, usd, null, Long.MAX_VALUE), 422, "AMOUNT_OUT_OF_RANGE");
        assertThat(api.post("/v1/fx-quotes")
                        .bearer(user.token())
                        .body(quoteBody(eur, usd, 100L, null))
                        .send()
                        .statusCode())
                .isEqualTo(400); // no Idempotency-Key
    }

    @Test
    void onlyAVerifiedUserOpensAccountsAndNeverASecondMainOne() {
        TestUsers.CreatedUser pending = users.pending(api);
        HttpResponse<String> early = api.post("/v1/accounts")
                .bearer(pending.token())
                .idempotencyKey(UUID.randomUUID().toString())
                .body("{\"currency\": \"USD\"}")
                .send();
        assertProblem(early, 409, "USER_NOT_ACTIVE");
        // EUR opens only with the identity check's approval, with its IBAN: asking for it is refused.
        assertProblem(open("EUR", UUID.randomUUID().toString()), 422, "CURRENCY_NOT_SUPPORTED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM accounts WHERE user_id = ?", Long.class, pending.id()))
                .isZero();
    }

    @Test
    void leftoversTooSmallToBuyBackLeaveAllAtOnceForNothing() {
        String usd = accountIn("USD");
        exchange(
                quote(eur, usd, null, 1L).get("id").asString(),
                UUID.randomUUID().toString());
        assertThat(TestUsers.balance(api, user, usd)).isEqualTo(1); // $0.01 buys less than a euro cent
        long eurBefore = TestUsers.balance(api, user, eur);

        JsonNode sweep = quote(usd, eur, 1L, null);
        assertThat(sweep.get("buy").get("amountMinor").asLong()).isZero();
        HttpResponse<String> swept =
                exchange(sweep.get("id").asString(), UUID.randomUUID().toString());
        assertThat(swept.statusCode()).as(swept.body()).isEqualTo(201);

        assertThat(TestUsers.balance(api, user, usd)).isZero();
        assertThat(TestUsers.balance(api, user, eur)).isEqualTo(eurBefore);
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM ledger_entries WHERE transaction_id = (SELECT transaction_id FROM fx_quotes"
                                + " WHERE id = ?)",
                        Long.class,
                        PublicId.decode(PublicId.FX_QUOTE, sweep.get("id").asString())
                                .orElseThrow()))
                .isEqualTo(2);
    }

    @Test
    void dustLeavesOnlyAsTheWholeBalance() {
        String usd = accountIn("USD");
        exchange(
                quote(eur, usd, null, 1L).get("id").asString(),
                UUID.randomUUID().toString());
        String sweep = quote(usd, eur, 1L, null).get("id").asString();
        exchange(
                quote(eur, usd, null, 1L).get("id").asString(),
                UUID.randomUUID().toString());

        // Part of the balance can't go for nothing, and the sweep priced before the balance grew is stale.
        assertProblem(quoteResponse(usd, eur, 1L, null), 422, "AMOUNT_OUT_OF_RANGE");
        assertProblem(exchange(sweep, UUID.randomUUID().toString()), 409, "QUOTE_EXPIRED");
        assertThat(TestUsers.balance(api, user, usd)).isEqualTo(2);
    }

    // --- Helpers

    private HttpResponse<String> open(String currency, String key) {
        return api.post("/v1/accounts")
                .bearer(user.token())
                .idempotencyKey(key)
                .body("{\"currency\": \"" + currency + "\"}")
                .send();
    }

    private String accountIn(String currency) {
        HttpResponse<String> opened = open(currency, UUID.randomUUID().toString());
        assertThat(opened.statusCode()).isEqualTo(201);
        return ApiClient.json(opened).get("id").asString();
    }

    private JsonNode quote(String from, String to, Long sell, Long buy) {
        HttpResponse<String> response = quoteResponse(from, to, sell, buy);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return ApiClient.json(response);
    }

    private HttpResponse<String> quoteResponse(String from, String to, Long sell, Long buy) {
        return api.post("/v1/fx-quotes")
                .bearer(user.token())
                .idempotencyKey(UUID.randomUUID().toString())
                .body(quoteBody(from, to, sell, buy))
                .send();
    }

    private static String quoteBody(String from, String to, Long sell, Long buy) {
        StringBuilder body = new StringBuilder("{\"fromAccountId\": \"" + from + "\", \"toAccountId\": \"" + to + "\"");
        if (sell != null) {
            body.append(", \"sellAmountMinor\": ").append(sell);
        }
        if (buy != null) {
            body.append(", \"buyAmountMinor\": ").append(buy);
        }
        return body.append("}").toString();
    }

    private HttpResponse<String> exchange(String quoteId, String key) {
        return api.post("/v1/fx-exchanges")
                .bearer(user.token())
                .idempotencyKey(key)
                .body("{\"quoteId\": \"" + quoteId + "\"}")
                .send();
    }

    private long position(String currency) {
        return jdbc.queryForObject("""
                SELECT coalesce(sum(e.amount_minor), 0) FROM ledger_entries e
                JOIN accounts a ON a.id = e.account_id WHERE a.internal_code = ?
                """, Long.class, "FX_POSITION_" + currency);
    }

    private static void assertProblem(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(ApiClient.json(response).get("code").asString()).isEqualTo(code);
    }
}
