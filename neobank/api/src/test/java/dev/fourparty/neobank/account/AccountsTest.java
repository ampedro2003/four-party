package dev.fourparty.neobank.account;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.neobank.ApiClient;
import dev.fourparty.neobank.IntegrationTest;
import dev.fourparty.neobank.TestUsers;
import dev.fourparty.neobank.user.UserRepository;
import dev.fourparty.neobank.user.UserStatus;
import dev.fourparty.neobank.user.VerificationJob;
import dev.fourparty.neobank.web.PublicId;
import java.net.http.HttpResponse;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;

/** Accounts: opened on approval, readable only by their owner, closed with the user. */
@IntegrationTest
class AccountsTest {

    @LocalServerPort
    int port;

    @Autowired
    TestUsers users;

    @Autowired
    VerificationJob verification;

    @Autowired
    UserRepository userRepository;

    @Autowired
    JdbcTemplate jdbc;

    ApiClient api;

    @BeforeEach
    void setUp() {
        api = new ApiClient(port);
    }

    @Test
    void approvalOpensOneEmptyEurAccountWithAValidIban() {
        TestUsers.CreatedUser user = users.active(api);

        JsonNode accounts = ApiClient.json(
                        api.get("/v1/accounts").bearer(user.token()).send())
                .get("data");

        assertThat(accounts).hasSize(1);
        JsonNode eur = accounts.get(0);
        assertThat(eur.get("id").asString()).startsWith("acc_");
        assertThat(eur.get("currency").asString()).isEqualTo("EUR");
        assertThat(eur.get("balance").get("amountMinor").asLong()).isZero();
        assertThat(eur.get("balance").get("currency").asString()).isEqualTo("EUR");
        assertThat(eur.get("status").asString()).isEqualTo("ACTIVE");
        String iban = eur.get("iban").asString();
        assertThat(iban).startsWith("PT").hasSize(25);
        assertThat(IbanTest.IndependentIbanCheck.isValid(iban)).isTrue();
    }

    @Test
    void usersWaitingOrRejectedHaveNoAccounts() {
        TestUsers.CreatedUser pending = users.pending(api);
        TestUsers.CreatedUser rejected = users.rejected(api);

        assertThat(ApiClient.json(
                                api.get("/v1/accounts").bearer(pending.token()).send())
                        .get("data"))
                .isEmpty();
        assertThat(ApiClient.json(
                                api.get("/v1/accounts").bearer(rejected.token()).send())
                        .get("data"))
                .isEmpty();
    }

    @Test
    void approvingTwiceNeverOpensASecondAccount() {
        TestUsers.CreatedUser user = users.active(api);

        assertThat(verification.decide(user.id())).isEqualTo(VerificationJob.Outcome.SKIPPED);
        assertThat(countAccounts(user.id())).isEqualTo(1);
    }

    @Test
    void ibansAreUniqueAcrossUsers() {
        String first = onlyAccount(users.active(api)).get("iban").asString();
        String second = onlyAccount(users.active(api)).get("iban").asString();

        assertThat(first).isNotEqualTo(second);
    }

    @Test
    void getsOneOfMyAccounts() {
        TestUsers.CreatedUser user = users.active(api);
        String accountId = onlyAccount(user).get("id").asString();

        HttpResponse<String> response =
                api.get("/v1/accounts/" + accountId).bearer(user.token()).send();

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(ApiClient.json(response).get("id").asString()).isEqualTo(accountId);
    }

    @Test
    void someoneElsesAccountIsNotFoundLikeAMissingOne() {
        TestUsers.CreatedUser owner = users.active(api);
        TestUsers.CreatedUser stranger = users.active(api);
        String ownersAccount = onlyAccount(owner).get("id").asString();

        HttpResponse<String> foreign = api.get("/v1/accounts/" + ownersAccount)
                .bearer(stranger.token())
                .send();
        HttpResponse<String> missing = api.get("/v1/accounts/" + PublicId.encode(PublicId.ACCOUNT, UUID.randomUUID()))
                .bearer(stranger.token())
                .send();
        HttpResponse<String> garbage =
                api.get("/v1/accounts/not-an-id").bearer(stranger.token()).send();

        for (HttpResponse<String> response : java.util.List.of(foreign, missing, garbage)) {
            assertThat(response.statusCode()).isEqualTo(404);
            assertThat(ApiClient.json(response).get("code").asString()).isEqualTo("NOT_FOUND");
            assertThat(ApiClient.json(response).get("detail"))
                    .isEqualTo(ApiClient.json(foreign).get("detail"));
        }
    }

    @Test
    void closingTheUserClosesTheirAccounts() {
        TestUsers.CreatedUser user = users.active(api);

        HttpResponse<String> close = closeUser(user);

        assertThat(close.statusCode()).isEqualTo(200);
        String status = jdbc.queryForObject("SELECT status FROM accounts WHERE user_id = ?", String.class, user.id());
        assertThat(status).isEqualTo("CLOSED");
    }

    @Test
    void aNonEmptyAccountStopsTheCloseAndNothingIsClosed() {
        TestUsers.CreatedUser user = users.active(api);
        // No top-ups until PR 4, so put money in directly. Restored afterwards: other tests (and PR 4's
        // invariant checks) share this database.
        jdbc.update("UPDATE accounts SET balance_minor = 500 WHERE user_id = ?", user.id());
        try {
            HttpResponse<String> close = closeUser(user);

            assertThat(close.statusCode()).isEqualTo(422);
            assertThat(ApiClient.json(close).get("code").asString()).isEqualTo("BALANCE_NOT_ZERO");
            assertThat(userRepository.findStatusById(user.id())).hasValue(UserStatus.ACTIVE); // rolled back
            assertThat(onlyAccount(user).get("status").asString()).isEqualTo("ACTIVE");
        } finally {
            jdbc.update("UPDATE accounts SET balance_minor = 0 WHERE user_id = ?", user.id());
        }
    }

    @Test
    void aFrozenAccountStopsTheClose() {
        TestUsers.CreatedUser user = users.active(api);
        jdbc.update("UPDATE accounts SET status = 'FROZEN' WHERE user_id = ? AND status = 'ACTIVE'", user.id());

        HttpResponse<String> close = closeUser(user);

        assertThat(close.statusCode()).isEqualTo(409);
        assertThat(ApiClient.json(close).get("code").asString()).isEqualTo("ACCOUNT_NOT_ACTIVE");
        assertThat(userRepository.findStatusById(user.id())).hasValue(UserStatus.ACTIVE);
    }

    private JsonNode onlyAccount(TestUsers.CreatedUser user) {
        JsonNode data = ApiClient.json(
                        api.get("/v1/accounts").bearer(user.token()).send())
                .get("data");
        assertThat(data).hasSize(1);
        return data.get(0);
    }

    private HttpResponse<String> closeUser(TestUsers.CreatedUser user) {
        return api.post("/v1/users/me/close")
                .bearer(user.token())
                .idempotencyKey(UUID.randomUUID().toString())
                .send();
    }

    private int countAccounts(UUID userId) {
        Integer count = jdbc.queryForObject("SELECT count(*) FROM accounts WHERE user_id = ?", Integer.class, userId);
        return count == null ? 0 : count;
    }
}
