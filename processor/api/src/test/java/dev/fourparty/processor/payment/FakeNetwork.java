package dev.fourparty.processor.payment;

import com.atlassian.oai.validator.OpenApiInteractionValidator;
import com.atlassian.oai.validator.model.Request;
import com.atlassian.oai.validator.model.SimpleRequest;
import com.atlassian.oai.validator.report.ValidationReport;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A card network's acquirer interface over real HTTP, for the processor's tests. Behaves as each test
 * chooses, records what it received, and answers resends of a message id with the first answer.
 */
public final class FakeNetwork implements AutoCloseable {

    public enum Mode {
        APPROVE,
        DECLINE_51,
        ISSUER_DOWN_91,
        SLOW,
        ERROR,
        /** 00 without an authorization code. */
        MALFORMED,
        /** 401: the network doesn't accept the processor's key. */
        REJECT_401
    }

    /**
     * The network's acquirer interface: every request the processor sends must match it, so the
     * processor can't drift from the spec it calls (ADR 0012).
     */
    private static final OpenApiInteractionValidator SPEC = OpenApiInteractionValidator.createForSpecificationUrl(
                    java.nio.file.Path.of("../../contracts/network/v1/acquirer.yaml")
                            .toAbsolutePath()
                            .normalize()
                            .toUri()
                            .toString())
            .build();

    /** Requests that broke the network's spec; tests assert this stays empty. */
    public final List<String> specViolations = new CopyOnWriteArrayList<>();

    public record Received(String path, JsonNode body, String authorization) {}

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HttpServer server;
    public final List<Received> received = new CopyOnWriteArrayList<>();
    private final ConcurrentHashMap<String, String> answers = new ConcurrentHashMap<>();
    public volatile Mode mode = Mode.APPROVE;
    public volatile int slowMillis = 1500;

    public FakeNetwork() {
        try {
            server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        server.createContext("/acquirer/v1/authorizations", this::authorize);
        server.createContext("/acquirer/v1/reversals", this::reverse);
        server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        server.start();
    }

    public String url() {
        return "http://localhost:" + server.getAddress().getPort() + "/acquirer";
    }

    public void reset() {
        received.clear();
        answers.clear();
        specViolations.clear();
        mode = Mode.APPROVE;
        slowMillis = 1500;
    }

    public List<Received> authorizations() {
        return received.stream()
                .filter(r -> r.path().endsWith("authorizations"))
                .toList();
    }

    public List<Received> reversals() {
        return received.stream().filter(r -> r.path().endsWith("reversals")).toList();
    }

    private void authorize(HttpExchange exchange) throws IOException {
        JsonNode body = read(exchange);
        String id = body.get("messageId").asString();
        switch (mode) {
            case REJECT_401 -> {
                send(exchange, 401, "{}");
                return;
            }
            case ERROR -> {
                send(exchange, 500, "{}");
                return;
            }
            case SLOW -> sleep(slowMillis);
            case MALFORMED -> {
                send(exchange, 200, "{\"messageId\": \"%s\", \"responseCode\": \"00\"}".formatted(id));
                return;
            }
            default -> {}
        }
        Mode now = mode;
        String answer = answers.computeIfAbsent(id, m -> switch (now) {
            case DECLINE_51 -> "{\"messageId\": \"%s\", \"responseCode\": \"51\"}".formatted(m);
            case ISSUER_DOWN_91 -> "{\"messageId\": \"%s\", \"responseCode\": \"91\"}".formatted(m);
            default ->
                "{\"messageId\": \"%s\", \"responseCode\": \"00\", \"authorizationCode\": \"A1B2C3\"}".formatted(m);
        });
        send(exchange, 200, answer);
    }

    private void reverse(HttpExchange exchange) throws IOException {
        JsonNode body = read(exchange);
        if (mode == Mode.ERROR) {
            send(exchange, 500, "{}");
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
        SimpleRequest.Builder request = new SimpleRequest.Builder(
                        Request.Method.POST, exchange.getRequestURI().getPath())
                .withBody(raw);
        exchange.getRequestHeaders().forEach((name, values) -> request.withHeader(name, values));
        SPEC.validateRequest(request.build()).getMessages().stream()
                .filter(m -> m.getLevel() == ValidationReport.Level.ERROR)
                .forEach(m -> specViolations.add(m.getKey() + ": " + m.getMessage()));
        JsonNode body = JSON.readTree(raw);
        received.add(new Received(
                exchange.getRequestURI().getPath(),
                body,
                exchange.getRequestHeaders().getFirst("Authorization")));
        return body;
    }

    private static void send(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        try {
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        } catch (IOException e) {
            // The client gave up (a timeout); nothing to do.
        }
    }

    private static void sleep(int millis) {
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
