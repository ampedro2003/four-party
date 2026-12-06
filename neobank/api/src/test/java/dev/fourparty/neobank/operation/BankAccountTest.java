package dev.fourparty.neobank.operation;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.neobank.ApiClient;
import dev.fourparty.neobank.IntegrationTest;
import dev.fourparty.neobank.TestUsers;
import java.net.http.HttpResponse;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import tools.jackson.databind.JsonNode;

/** Linking, listing and removing bank accounts; each response checked against the spec. */
@IntegrationTest
class BankAccountTest {

    @LocalServerPort
    int port;

    @Autowired
    TestUsers users;

    ApiClient api;
    TestUsers.CreatedUser user;

    @BeforeEach
    void setUp() {
        api = new ApiClient(port);
        user = users.active(api);
    }

    @Test
    void linksAnIbanTypedWithSpacesAndLowerCase() {
        String iban = Ibans.settles();
        String typed = iban.toLowerCase().replaceAll("(.{4})", "$1 ");

        HttpResponse<String> response = link(typed, "  Ana Silva ");

        assertThat(response.statusCode()).isEqualTo(201);
        JsonNode account = ApiClient.json(response);
        assertThat(account.get("id").asString()).startsWith("bac_");
        assertThat(account.get("iban").asString()).isEqualTo(iban);
        assertThat(account.get("holderName").asString()).isEqualTo("Ana Silva");
        assertThat(list()).hasSize(1);
    }

    @Test
    void refusesInvalidAndCaisIbans() {
        String valid = Ibans.settles();
        String wrongCheckDigits = valid.substring(0, 2) + (valid.charAt(2) == '9' ? "0" : "9") + valid.substring(3);
        assertThat(code(link(wrongCheckDigits, "Ana"))).isEqualTo("IBAN_INVALID");
        assertThat(code(link("not an iban", "Ana"))).isEqualTo("IBAN_INVALID");

        String mine = ApiClient.json(
                        api.get("/v1/accounts").bearer(user.token()).send())
                .get("data")
                .get(0)
                .get("iban")
                .asString();
        assertThat(code(link(mine, "Ana"))).isEqualTo("IBAN_IS_CAIS");
    }

    @Test
    void refusesABlankHolderName() {
        assertThat(code(link(Ibans.settles(), "   "))).isEqualTo("VALIDATION_FAILED");
    }

    @Test
    void linksTheSameIbanOnlyOnceButAgainAfterRemoving() {
        String iban = Ibans.settles();
        String id = ApiClient.json(link(iban, "Ana")).get("id").asString();

        HttpResponse<String> again = link(iban, "Ana");
        assertThat(again.statusCode()).isEqualTo(409);
        assertThat(code(again)).isEqualTo("BANK_ACCOUNT_ALREADY_LINKED");

        assertThat(remove(id).statusCode()).isEqualTo(204);
        assertThat(link(iban, "Ana").statusCode()).isEqualTo(201);
    }

    @Test
    void allowsAtMostFive() {
        for (int i = 0; i < 5; i++) {
            assertThat(link(Ibans.settles(), "Ana").statusCode()).isEqualTo(201);
        }
        assertThat(code(link(Ibans.settles(), "Ana"))).isEqualTo("TOO_MANY_BANK_ACCOUNTS");
    }

    @Test
    void removingIsIdempotentAndHidesTheAccount() {
        String id = ApiClient.json(link(Ibans.settles(), "Ana")).get("id").asString();

        assertThat(remove(id).statusCode()).isEqualTo(204);
        assertThat(remove(id).statusCode()).isEqualTo(204);
        assertThat(list()).isEmpty();
    }

    @Test
    void cannotRemoveSomeoneElses() {
        String id = ApiClient.json(link(Ibans.settles(), "Ana")).get("id").asString();
        TestUsers.CreatedUser stranger = users.active(api);

        HttpResponse<String> response =
                api.delete("/v1/bank-accounts/" + id).bearer(stranger.token()).send();

        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(list()).hasSize(1);
        assertThat(api.delete("/v1/bank-accounts/bac_nonsense")
                        .bearer(user.token())
                        .send()
                        .statusCode())
                .isEqualTo(404);
    }

    private HttpResponse<String> link(String iban, String holderName) {
        return api.post("/v1/bank-accounts")
                .bearer(user.token())
                .idempotencyKey(UUID.randomUUID().toString())
                .body("{\"iban\": \"%s\", \"holderName\": \"%s\"}".formatted(iban, holderName))
                .send();
    }

    private HttpResponse<String> remove(String id) {
        return api.delete("/v1/bank-accounts/" + id).bearer(user.token()).send();
    }

    private JsonNode list() {
        return ApiClient.json(api.get("/v1/bank-accounts").bearer(user.token()).send())
                .get("data");
    }

    private static String code(HttpResponse<String> response) {
        return ApiClient.json(response).get("code").asString();
    }
}
