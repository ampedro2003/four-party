package dev.fourparty.processor.error;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.processor.ApiClient;
import dev.fourparty.processor.IntegrationTest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.CannotCreateTransactionException;

/**
 * With no database connection to be had within the pool's timeout, the processor answers at once with
 * {@code 503 OVERLOADED} and {@code Retry-After}, instead of letting requests queue (ADR 0044).
 */
@IntegrationTest
class OverloadTest {

    static final String OPERATOR_KEY = "dev-operator-key-change-me";

    @LocalServerPort
    int port;

    @Autowired
    DataSource dataSource;

    @Autowired
    ApiExceptionHandler handler;

    ApiClient api;
    String key;

    @BeforeEach
    void setUp() {
        api = new ApiClient(port);
        String code = "shop-" + ThreadLocalRandom.current().nextInt(1_000_000_000);
        api.put("/admin/v1/merchants/" + code).bearer(OPERATOR_KEY).body("""
                        {"name": "Busy Bakery", "mcc": "5462", "city": "Porto", "country": "PT"}
                        """).send();
        key = ApiClient.json(api.put("/admin/v1/merchants/" + code + "/api-keys/till")
                        .bearer(OPERATOR_KEY)
                        .send())
                .get("key")
                .asString();
    }

    @Test
    void aPoolWithNoFreeConnectionAnswersOverloadedAtOnce() throws SQLException {
        List<Connection> held = new ArrayList<>();
        try {
            holdEveryConnection(held);
            long started = System.nanoTime();

            HttpResponse<String> response = api.post("/v1/payments")
                    .bearer(key)
                    .idempotencyKey(UUID.randomUUID().toString())
                    .body("""
                            {"amount": {"amountMinor": 350, "currency": "EUR"},
                             "card": {"number": "4895370000000015", "expMonth": 12, "expYear": 2029},
                             "entryMode": "CONTACTLESS"}
                            """)
                    .send();

            assertThat(response.statusCode()).isEqualTo(503);
            assertThat(ApiClient.json(response).get("code").asString()).isEqualTo("OVERLOADED");
            assertThat(response.headers().firstValue("Retry-After")).hasValue("1");
            // The pool's 1 s timeout, not HikariCP's default of 30 s.
            assertThat((System.nanoTime() - started) / 1_000_000).isLessThan(5_000);
        } finally {
            for (Connection connection : held) {
                connection.close();
            }
        }
    }

    @Test
    void noConnectionForATransactionIsOverloadedToo() {
        var answer = handler.overloaded(
                new CannotCreateTransactionException("Could not open JDBC Connection for transaction"),
                new MockHttpServletRequest("POST", "/v1/payments/pay_1/capture"));

        assertThat(answer.getStatusCode().value()).isEqualTo(503);
        assertThat(answer.getBody().code()).isEqualTo("OVERLOADED");
        assertThat(answer.getHeaders().getFirst("Retry-After")).isEqualTo("1");
    }

    /** Borrows connections until the pool has none left: what a stall under load looks like to a request. */
    private void holdEveryConnection(List<Connection> held) {
        while (true) {
            try {
                held.add(dataSource.getConnection());
            } catch (SQLException exhausted) {
                return;
            }
        }
    }
}
