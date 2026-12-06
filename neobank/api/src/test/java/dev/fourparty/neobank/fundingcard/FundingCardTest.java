package dev.fourparty.neobank.fundingcard;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.neobank.ApiClient;
import dev.fourparty.neobank.IntegrationTest;
import dev.fourparty.neobank.TestUsers;
import java.net.http.HttpResponse;
import java.time.Year;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;

/** Linking, listing and removing funding cards (ADR 0016). Every response is checked against the spec. */
@IntegrationTest
class FundingCardTest {

    static final int NEXT_YEAR = Year.now().getValue() + 1;

    @LocalServerPort
    int port;

    @Autowired
    TestUsers users;

    @Autowired
    JdbcTemplate jdbc;

    ApiClient api;
    TestUsers.CreatedUser user;

    @BeforeEach
    void setUp() {
        api = new ApiClient(port);
        user = users.active(api);
    }

    @Test
    void linksACardAndKeepsOnlyDisplayData() {
        HttpResponse<String> response = link("4242 4242 4242 4242", 12, NEXT_YEAR, "123", key());

        assertThat(response.statusCode()).isEqualTo(201);
        JsonNode card = ApiClient.json(response);
        assertThat(card.get("id").asString()).startsWith("card_");
        assertThat(card.get("brand").asString()).isEqualTo("VISA");
        assertThat(card.get("last4").asString()).isEqualTo("4242");
        assertThat(card.get("expMonth").asInt()).isEqualTo(12);
        assertThat(card.has("number")).isFalse();
        assertThat(card.has("cvv")).isFalse();
        assertThat(response.body()).doesNotContain("4242424242424242");

        JsonNode list = ApiClient.json(
                        api.get("/v1/funding-cards").bearer(user.token()).send())
                .get("data");
        assertThat(list).hasSize(1);
    }

    @Test
    void theCardNumberIsNowhereInTheDatabase() {
        String number = "4000056655665556";
        assertThat(link(number, 1, NEXT_YEAR, "987", key()).statusCode()).isEqualTo(201);

        List<String> tables = jdbc.queryForList("""
                SELECT table_name FROM information_schema.tables
                WHERE table_schema = 'public' AND table_type = 'BASE TABLE'
                """, String.class);
        assertThat(tables).contains("funding_cards", "fake_card_tokens", "idempotency_keys");
        for (String table : tables) {
            Integer rows = jdbc.queryForObject(
                    "SELECT count(*) FROM \"" + table + "\" t WHERE t::text LIKE ?", Integer.class, "%" + number + "%");
            assertThat(rows).as("rows in %s holding the card number", table).isZero();
        }
    }

    @Test
    void mastercardIsAcceptedAndOtherBrandsAreNot() {
        assertThat(ApiClient.json(link("5555555555554444", 6, NEXT_YEAR, "123", key()))
                        .get("brand")
                        .asString())
                .isEqualTo("MASTERCARD");
        assertThat(code(link("6011111111111117", 6, NEXT_YEAR, "123", key()))).isEqualTo("CARD_NOT_SUPPORTED");
    }

    @Test
    void refusesBadNumbersCodesExpiredCardsAndCardsTheBankRefuses() {
        assertThat(code(link("4242424242424241", 1, NEXT_YEAR, "123", key()))).isEqualTo("CARD_INVALID");
        assertThat(code(link("4242", 1, NEXT_YEAR, "123", key()))).isEqualTo("CARD_INVALID");
        assertThat(code(link("4242424242424242", 1, NEXT_YEAR, "12", key()))).isEqualTo("CARD_INVALID");
        assertThat(code(link("4242424242424242", 1, 2020, "123", key()))).isEqualTo("CARD_EXPIRED");
        assertThat(code(link("4242424242424242", 13, NEXT_YEAR, "123", key()))).isEqualTo("VALIDATION_FAILED");
        assertThat(code(link("4000000000000341", 1, NEXT_YEAR, "123", key()))).isEqualTo("CARD_INVALID");
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM funding_cards WHERE user_id = ?", Integer.class, user.id()))
                .isZero();
    }

    @Test
    void theSameCardOnlyOnceAndAtMostFive() {
        assertThat(link("4242424242424242", 1, NEXT_YEAR, "123", key()).statusCode())
                .isEqualTo(201);
        assertThat(code(link("4242 4242 4242 4242", 2, NEXT_YEAR, "456", key())))
                .isEqualTo("CARD_ALREADY_LINKED");

        for (String number : List.of("5555555555554444", "4000000000000002", "4000000000009995", "4000056655665556")) {
            assertThat(link(number, 1, NEXT_YEAR, "123", key()).statusCode()).isEqualTo(201);
        }
        assertThat(code(link("4012888888881881", 1, NEXT_YEAR, "123", key()))).isEqualTo("TOO_MANY_FUNDING_CARDS");
    }

    @Test
    void aRepeatedKeyReturnsTheSameCardAndADifferentCardWithItIsRefused() {
        String key = key();
        HttpResponse<String> first = link("4242424242424242", 1, NEXT_YEAR, "123", key);
        HttpResponse<String> again = link("4242424242424242", 1, NEXT_YEAR, "123", key);

        assertThat(again.statusCode()).isEqualTo(201);
        assertThat(again.headers().firstValue("Idempotent-Replayed")).hasValue("true");
        assertThat(ApiClient.json(again).get("id").asString())
                .isEqualTo(ApiClient.json(first).get("id").asString());
        assertThat(code(link("5555555555554444", 1, NEXT_YEAR, "123", key))).isEqualTo("IDEMPOTENCY_KEY_REUSED");
    }

    @Test
    void removingHidesTheCardAndCanBeRepeated() {
        String id = ApiClient.json(link("4242424242424242", 1, NEXT_YEAR, "123", key()))
                .get("id")
                .asString();

        assertThat(api.delete("/v1/funding-cards/" + id)
                        .bearer(user.token())
                        .send()
                        .statusCode())
                .isEqualTo(204);
        assertThat(api.delete("/v1/funding-cards/" + id)
                        .bearer(user.token())
                        .send()
                        .statusCode())
                .isEqualTo(204);

        assertThat(ApiClient.json(api.get("/v1/funding-cards")
                                .bearer(user.token())
                                .send())
                        .get("data"))
                .isEmpty();
        // Removed, so the same card can be linked again.
        assertThat(link("4242424242424242", 1, NEXT_YEAR, "123", key()).statusCode())
                .isEqualTo(201);
    }

    @Test
    void someoneElsesCardIsNotFound() {
        String id = ApiClient.json(link("4242424242424242", 1, NEXT_YEAR, "123", key()))
                .get("id")
                .asString();
        TestUsers.CreatedUser other = users.active(api);

        assertThat(api.delete("/v1/funding-cards/" + id)
                        .bearer(other.token())
                        .send()
                        .statusCode())
                .isEqualTo(404);
    }

    private HttpResponse<String> link(String number, int month, int year, String cvv, String key) {
        return api.post("/v1/funding-cards")
                .bearer(user.token())
                .idempotencyKey(key)
                .body("""
                        {"number": "%s", "expMonth": %d, "expYear": %d, "cvv": "%s"}
                        """.formatted(number, month, year, cvv))
                .send();
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private static String code(HttpResponse<String> response) {
        return ApiClient.json(response).get("code").asString();
    }
}
