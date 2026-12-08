package dev.fourparty.network;

import dev.fourparty.network.contract.OpenApiContract;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A tiny HTTP client for integration tests. Every response to a contract path is checked against
 * contracts/network/v1/operator.yaml (ADR 0012), so each test of an endpoint also tests the contract,
 * error paths included, without anyone having to remember to.
 */
public final class ApiClient {

    private static final OpenApiContract CONTRACT = OpenApiContract.operator();
    /** The acquirer interface, served under /acquirer (C2). */
    public static final OpenApiContract ACQUIRER =
            OpenApiContract.load(java.nio.file.Path.of("../../contracts/network/v1/acquirer.yaml"));

    /** The issuer interface: what the network sends to issuers (checked as requests). */
    public static final OpenApiContract ISSUER =
            OpenApiContract.load(java.nio.file.Path.of("../../contracts/network/v1/issuer.yaml"));

    /** The issuer API: what issuers call, under /issuer (ADR 0036). */
    public static final OpenApiContract ISSUER_API =
            OpenApiContract.load(java.nio.file.Path.of("../../contracts/network/v1/issuer-api.yaml"));

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final String baseUrl;

    public ApiClient(int port) {
        this.baseUrl = "http://localhost:" + port;
    }

    /** Starts a request: {@code api.post("/v1/users").idempotencyKey(k).body(json).send()}. */
    public Call post(String path) {
        return new Call("POST", path);
    }

    public Call get(String path) {
        return new Call("GET", path);
    }

    public Call delete(String path) {
        return new Call("DELETE", path);
    }

    public Call put(String path) {
        return new Call("PUT", path);
    }

    public Call patch(String path) {
        return new Call("PATCH", path);
    }

    public static JsonNode json(HttpResponse<String> response) {
        return JSON.readTree(response.body());
    }

    public final class Call {
        private final String method;
        private final String path;
        private final List<String> headers = new ArrayList<>();
        private String body;
        private boolean checkContract = true;
        private OpenApiContract contract = CONTRACT;

        private Call(String method, String path) {
            this.method = method;
            this.path = path;
        }

        public Call header(String name, String value) {
            headers.add(name);
            headers.add(value);
            return this;
        }

        public Call idempotencyKey(String key) {
            return header("Idempotency-Key", key);
        }

        public Call bearer(String token) {
            return header("Authorization", "Bearer " + token);
        }

        public Call body(String json) {
            this.body = json;
            return header("Content-Type", "application/json");
        }

        /** Checks the response against another spec (the network has several). */
        public Call against(OpenApiContract spec) {
            this.contract = spec;
            return this;
        }

        /** For requests deliberately outside the contract: unknown paths, wrong methods, actuator. */
        public Call withoutContractCheck() {
            this.checkContract = false;
            return this;
        }

        public HttpResponse<String> send() {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUrl + path))
                    .timeout(Duration.ofSeconds(30))
                    .method(
                            method,
                            body == null
                                    ? HttpRequest.BodyPublishers.noBody()
                                    : HttpRequest.BodyPublishers.ofString(body));
            if (!headers.isEmpty()) {
                request.headers(headers.toArray(String[]::new));
            }
            try {
                HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
                if (checkContract) {
                    contract.assertMatches(response);
                }
                return response;
            } catch (IOException e) {
                throw new IllegalStateException(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }
}
