package dev.fourparty.neobank.web;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.neobank.ApiClient;
import dev.fourparty.neobank.IntegrationTest;
import dev.fourparty.neobank.TestUsers;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;

/** Cross-cutting HTTP behaviour: Request-Id (conventions §10) and Problem Details for every error. */
@IntegrationTest
class RequestIdAndErrorsTest {

    @LocalServerPort
    int port;

    @Autowired
    TestUsers users;

    ApiClient api;

    @BeforeEach
    void setUp() {
        api = new ApiClient(port);
    }

    @Test
    void echoesTheClientsRequestId() {
        HttpResponse<String> response =
                api.get("/v1/users/me").header("Request-Id", "abc-123").send();

        assertThat(response.headers().firstValue("Request-Id")).hasValue("abc-123");
    }

    @Test
    void generatesARequestIdWhenMissingOrUnsafe() {
        HttpResponse<String> missing = api.get("/v1/users/me").send();
        HttpResponse<String> unsafe =
                api.get("/v1/users/me").header("Request-Id", "has spaces").send();

        assertThat(missing.headers().firstValue("Request-Id"))
                .hasValueSatisfying(id -> assertThat(id).hasSize(36));
        assertThat(unsafe.headers().firstValue("Request-Id"))
                .hasValueSatisfying(id -> assertThat(id).hasSize(36));
    }

    @Test
    void anUnknownPathIsAProblemJson404() {
        TestUsers.CreatedUser user = users.pending(api);

        HttpResponse<String> response = api.get("/v1/nothing-here")
                .bearer(user.token())
                .withoutContractCheck()
                .send();

        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(response.headers().firstValue("Content-Type"))
                .hasValueSatisfying(type -> assertThat(type).startsWith("application/problem+json"));
        assertThat(ApiClient.json(response).get("code").asString()).isEqualTo("NOT_FOUND");
    }

    @Test
    void aWrongMethodIsAProblemJson405() {
        TestUsers.CreatedUser user = users.pending(api);

        HttpResponse<String> response = api.post("/v1/users/me")
                .bearer(user.token())
                .withoutContractCheck()
                .send();

        assertThat(response.statusCode()).isEqualTo(405);
        assertThat(ApiClient.json(response).get("code").asString()).isEqualTo("METHOD_NOT_ALLOWED");
    }
}
