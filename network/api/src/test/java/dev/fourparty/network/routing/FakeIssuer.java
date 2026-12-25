package dev.fourparty.network.routing;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * An issuer for routing tests: a real HTTP server implementing the issuer interface's shape, whose
 * behaviour each test sets (answer, delay, error). Like a real issuer, it answers a repeated
 * messageId with the answer it gave the first time, and it records every request.
 */
public final class FakeIssuer implements AutoCloseable {

    public enum Mode {
        APPROVE,
        DECLINE_51,
        SLOW,
        ERROR,
        /** 00 without an authorization code: malformed. */
        MALFORMED,
        /** 94: the issuer saw different content under this message id. */
        DUPLICATE_94
    }

    public record Received(String path, JsonNode body, String authorization, String raw) {}

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HttpServer server;
    public final List<Received> received = new CopyOnWriteArrayList<>();
    private final ConcurrentHashMap<String, String> answers = new ConcurrentHashMap<>();
    public volatile Mode mode = Mode.APPROVE;
    volatile long slowMillis = 1_500;

    public FakeIssuer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/network/v1/authorizations", this::authorize);
        server.createContext("/network/v1/reversals", this::reverse);
        server.createContext("/network/v1/authorization-advices", this::advise);
        server.createContext("/network/v1/clearing-batches", this::clearing);
        server.createContext("/network/v1/settlement-reports", this::settlement);
        server.createContext("/network/v1/dispute-updates", this::disputeUpdate);
        server.start();
    }

    public String endpoint() {
        return "http://localhost:" + server.getAddress().getPort() + "/network";
    }

    public List<Received> authorizations() {
        return received.stream()
                .filter(r -> r.path().endsWith("authorizations"))
                .toList();
    }

    /** Clearing batches received (C3), including resends. */
    public List<Received> clearingBatches() {
        return received.stream()
                .filter(r -> r.path().endsWith("clearing-batches"))
                .toList();
    }

    /** Settlement reports received (C4), including resends. */
    public List<Received> settlementReports() {
        return received.stream()
                .filter(r -> r.path().endsWith("settlement-reports"))
                .toList();
    }

    public List<Received> reversals() {
        return received.stream().filter(r -> r.path().endsWith("reversals")).toList();
    }

    private void authorize(HttpExchange exchange) throws IOException {
        JsonNode body = read(exchange);
        String messageId = body.get("messageId").asString();
        switch (mode) {
            case ERROR -> {
                send(exchange, 500, "{}");
                return;
            }
            case SLOW -> sleep(slowMillis);
            case MALFORMED -> {
                send(exchange, 200, "{\"messageId\": \"%s\", \"responseCode\": \"00\"}".formatted(messageId));
                return;
            }
            case DUPLICATE_94 -> {
                send(exchange, 200, "{\"messageId\": \"%s\", \"responseCode\": \"94\"}".formatted(messageId));
                return;
            }
            default -> {}
        }
        String answer = answers.computeIfAbsent(
                messageId,
                id -> mode == Mode.DECLINE_51
                        ? "{\"messageId\": \"%s\", \"responseCode\": \"51\"}".formatted(id)
                        : "{\"messageId\": \"%s\", \"responseCode\": \"00\", \"authorizationCode\": \"A1B2C3\"}"
                                .formatted(id));
        send(exchange, 200, answer);
    }

    private void clearing(HttpExchange exchange) throws IOException {
        JsonNode body = read(exchange);
        if (mode == Mode.ERROR) {
            send(exchange, 503, "{}");
            return;
        }
        send(
                exchange,
                200,
                "{\"batchId\": \"%s\"}".formatted(body.get("batchId").asString()));
    }

    private void settlement(HttpExchange exchange) throws IOException {
        JsonNode body = read(exchange);
        if (mode == Mode.ERROR) {
            send(exchange, 503, "{}");
            return;
        }
        send(
                exchange,
                200,
                "{\"reportId\": \"%s\"}".formatted(body.get("reportId").asString()));
    }

    private void disputeUpdate(HttpExchange exchange) throws IOException {
        JsonNode body = read(exchange);
        if (mode == Mode.ERROR) {
            send(exchange, 503, "{}");
            return;
        }
        send(
                exchange,
                200,
                "{\"updateId\": \"%s\"}".formatted(body.get("updateId").asString()));
    }

    public List<Received> disputeUpdates() {
        return received.stream()
                .filter(r -> r.path().endsWith("dispute-updates"))
                .toList();
    }

    /** Stand-in advices received (ADR 0045), including resends. */
    public List<Received> advices() {
        return received.stream()
                .filter(r -> r.path().endsWith("authorization-advices"))
                .toList();
    }

    private void advise(HttpExchange exchange) throws IOException {
        JsonNode body = read(exchange);
        if (mode == Mode.ERROR) {
            send(exchange, 503, "{}");
            return;
        }
        send(
                exchange,
                200,
                "{\"messageId\": \"%s\", \"outcome\": \"HELD\"}"
                        .formatted(body.get("messageId").asString()));
    }

    private void reverse(HttpExchange exchange) throws IOException {
        JsonNode body = read(exchange);
        if (mode == Mode.ERROR) {
            send(exchange, 503, "{}");
            return;
        }
        send(
                exchange,
                200,
                "{\"messageId\": \"%s\", \"responseCode\": \"00\"}"
                        .formatted(body.get("messageId").asString()));
    }

    private JsonNode read(HttpExchange exchange) throws IOException {
        String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        JsonNode body = JSON.readTree(raw);
        received.add(new Received(
                exchange.getRequestURI().getPath(),
                body,
                exchange.getRequestHeaders().getFirst("Authorization"),
                raw));
        return body;
    }

    private static void send(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
