package dev.fourparty.neobank.operation;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.neobank.ApiClient;
import dev.fourparty.neobank.IntegrationTest;
import dev.fourparty.neobank.TestUsers;
import java.net.http.HttpResponse;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.TestPropertySource;

/** With {@code neobank.sandbox.enabled=false}, as anywhere real, the sandbox endpoints don't exist. */
@IntegrationTest
@TestPropertySource(properties = "neobank.sandbox.enabled=false")
class SandboxDisabledTest {

    @LocalServerPort
    int port;

    @Autowired
    TestUsers users;

    @Test
    void theSandboxIsNotFound() {
        ApiClient api = new ApiClient(port);
        TestUsers.CreatedUser user = users.active(api);

        HttpResponse<String> response = api.post("/v1/sandbox/incoming-transfers")
                .bearer(user.token())
                .idempotencyKey(UUID.randomUUID().toString())
                .body("""
                        {"iban": "PT50003300000000000000154", "senderName": "X", "amount": {"amountMinor": 1, "currency": "EUR"}}
                        """)
                .send();

        assertThat(response.statusCode()).isEqualTo(404);
    }

    @Test
    void theN1TopUpIsNotFoundEither() {
        ApiClient api = new ApiClient(port);
        TestUsers.CreatedUser user = users.active(api);

        HttpResponse<String> response = TestUsers.topUp(
                api,
                user,
                TestUsers.mainAccountId(api, user),
                100,
                UUID.randomUUID().toString());

        assertThat(response.statusCode()).isEqualTo(404);
    }
}
