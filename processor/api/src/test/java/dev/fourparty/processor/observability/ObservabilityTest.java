package dev.fourparty.processor.observability;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.processor.ApiClient;
import dev.fourparty.processor.IntegrationTest;
import dev.fourparty.processor.payment.FakeNetwork;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * PL5 (ADR 0039): a call to the network carries the trace it is part of, and Prometheus can scrape the
 * processor's metrics, including those calls, by path with ids collapsed.
 */
@IntegrationTest
class ObservabilityTest {

    static final String OPERATOR_KEY = "dev-operator-key-change-me";
    static final FakeNetwork NETWORK = new FakeNetwork();

    @DynamicPropertySource
    static void network(DynamicPropertyRegistry registry) {
        registry.add("processor.network.url", NETWORK::url);
        registry.add("processor.network.key", () -> "test-acquirer-key");
    }

    @AfterAll
    static void stopNetwork() {
        NETWORK.close();
    }

    @LocalServerPort
    int port;

    @Test
    void aPaymentsCallToTheNetworkCarriesItsTraceAndIsMeasured() {
        ApiClient api = new ApiClient(port);
        String code = "shop-" + ThreadLocalRandom.current().nextInt(1_000_000_000);
        api.put("/admin/v1/merchants/" + code).bearer(OPERATOR_KEY).body("""
                        {"name": "Coffee Corner", "mcc": "5814", "city": "Lisboa", "country": "PT"}
                        """).send();
        String key = ApiClient.json(api.put("/admin/v1/merchants/" + code + "/api-keys/till")
                        .bearer(OPERATOR_KEY)
                        .send())
                .get("key")
                .asString();

        int status = api.post("/v1/payments")
                .bearer(key)
                .idempotencyKey(UUID.randomUUID().toString())
                .body("""
                        {"amount": {"amountMinor": 1200, "currency": "EUR"},
                         "card": {"number": "4895370000000015", "expMonth": 12, "expYear": 2029},
                         "entryMode": "CONTACTLESS"}
                        """)
                .send()
                .statusCode();
        assertThat(status).isEqualTo(201);

        // W3C trace context: version, 32-hex trace id, 16-hex span id, flags.
        assertThat(NETWORK.authorizations()).isNotEmpty();
        assertThat(NETWORK.authorizations().getLast().traceparent())
                .matches("00-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}");

        String metrics =
                api.get("/actuator/prometheus").withoutContractCheck().send().body();
        assertThat(metrics).contains("http_client_requests_seconds_count").contains("/acquirer/v1/authorizations");
        assertThat(metrics).contains("http_server_requests_seconds_count").contains("uri=\"/v1/payments\"");
    }
}
