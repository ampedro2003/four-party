package dev.fourparty.neobank.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.neobank.ApiClient;
import dev.fourparty.neobank.IntegrationTest;
import dev.fourparty.neobank.TestUsers;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import tools.jackson.databind.JsonNode;

/** {@code GET /v1/accounts/{id}/transactions}: newest first, keyset pagination without gaps or repeats. */
@IntegrationTest
class HistoryTest {

    @LocalServerPort
    int port;

    @Autowired
    TestUsers users;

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
    void aNewAccountHasAnEmptyHistory() {
        JsonNode page = ApiClient.json(history(null, null));

        assertThat(page.get("data")).isEmpty();
        assertThat(page.has("nextCursor")).isFalse();
    }

    @Test
    void walksAllPagesNewestFirstWithoutGapsOrRepeats() {
        for (long amount = 1; amount <= 5; amount++) {
            TestUsers.topUp(
                    api, user, accountId, amount * 100, UUID.randomUUID().toString());
        }

        List<Long> amounts = new ArrayList<>();
        List<Integer> pageSizes = new ArrayList<>();
        String cursor = null;
        do {
            JsonNode page = ApiClient.json(history(2, cursor));
            pageSizes.add(page.get("data").size());
            page.get("data")
                    .forEach(t -> amounts.add(t.get("amount").get("amountMinor").asLong()));
            cursor = page.has("nextCursor") ? page.get("nextCursor").asString() : null;
        } while (cursor != null);

        assertThat(pageSizes).containsExactly(2, 2, 1);
        assertThat(amounts).containsExactly(500L, 400L, 300L, 200L, 100L);
    }

    @Test
    void refusesALimitOutOfRangeAndAForgedCursor() {
        // A cursor that decodes but names no real time (base64url of "-9223372036854775808:<uuid>").
        String forged = java.util.Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(("-9223372036854775808:" + UUID.randomUUID())
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        for (HttpResponse<String> response : List.of(
                history(0, null),
                history(201, null),
                history(10, "not-a-cursor"),
                history(10, forged),
                api.get("/v1/accounts/" + accountId + "/transactions?limit=abc")
                        .bearer(user.token())
                        .send())) {
            assertThat(response.statusCode()).isEqualTo(400);
            assertThat(ApiClient.json(response).get("code").asString()).isEqualTo("VALIDATION_FAILED");
        }
    }

    @Test
    void someoneElsesHistoryIsNotFound() {
        TestUsers.CreatedUser stranger = users.active(api);

        HttpResponse<String> response = api.get("/v1/accounts/" + accountId + "/transactions")
                .bearer(stranger.token())
                .send();

        assertThat(response.statusCode()).isEqualTo(404);
    }

    private HttpResponse<String> history(Integer limit, String cursor) {
        StringBuilder path = new StringBuilder("/v1/accounts/" + accountId + "/transactions");
        String separator = "?";
        if (limit != null) {
            path.append(separator).append("limit=").append(limit);
            separator = "&";
        }
        if (cursor != null) {
            path.append(separator).append("cursor=").append(cursor);
        }
        return api.get(path.toString()).bearer(user.token()).send();
    }
}
