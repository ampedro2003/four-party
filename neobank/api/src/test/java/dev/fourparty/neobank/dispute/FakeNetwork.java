package dev.fourparty.neobank.dispute;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.fourparty.neobank.web.PublicId;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The card network's issuer API for dispute tests (contracts/network/v1/issuer-api.yaml): a real HTTP
 * server keeping each dispute as the issuer sees it. Like the network, filing is idempotent by the
 * issuer's id, and accepting or escalating a dispute twice returns it.
 */
final class FakeNetwork implements AutoCloseable {

    enum Mode {
        OK,
        REFUSE,
        DOWN,
        /** 404 from something that isn't the network (a proxy, a wrong URL). */
        MISROUTED
    }

    static final JsonMapper JSON = JsonMapper.builder().build();

    private final HttpServer server;
    final Map<String, ObjectNode> disputes = new ConcurrentHashMap<>();
    private final Map<String, String> byIssuerId = new ConcurrentHashMap<>();
    final List<String> authorizations = new CopyOnWriteArrayList<>();
    volatile Mode mode = Mode.OK;

    FakeNetwork() throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/issuer/v1/disputes", this::handle);
        server.start();
    }

    String url() {
        return "http://localhost:" + server.getAddress().getPort();
    }

    ObjectNode byIssuerDisputeId(String issuerDisputeId) {
        return disputes.get(byIssuerId.get(issuerDisputeId));
    }

    private void handle(HttpExchange exchange) throws IOException {
        authorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        if (mode == Mode.DOWN) {
            send(exchange, 503, "{}");
            return;
        }
        if (mode == Mode.MISROUTED) {
            send(exchange, 404, "<html>Not Found</html>");
            return;
        }
        String path = exchange.getRequestURI().getPath();
        if (path.equals("/issuer/v1/disputes")) {
            if (mode == Mode.REFUSE) {
                send(exchange, 422, "{\"code\": \"NOT_CLEARED\", \"status\": 422}");
                return;
            }
            JsonNode request = JSON.readTree(body);
            String issuerId = request.get("issuerDisputeId").asString();
            String id = byIssuerId.computeIfAbsent(issuerId, k -> {
                String networkId = PublicId.encode("dsp", UUID.randomUUID());
                ObjectNode d = JSON.createObjectNode();
                d.put("id", networkId);
                d.put("issuerDisputeId", issuerId);
                d.put("originalMessageId", request.get("originalMessageId").asString());
                d.set("amount", request.get("amount"));
                d.put("reasonCode", request.get("reasonCode").asString());
                d.put("status", "OPEN");
                d.put("respondBy", Instant.now().plusSeconds(864_000).toString());
                d.put("createdAt", Instant.now().toString());
                d.put("updatedAt", Instant.now().toString());
                disputes.put(networkId, d);
                return networkId;
            });
            send(exchange, 201, JSON.writeValueAsString(disputes.get(id)));
            return;
        }
        String[] parts = path.split("/"); // "", issuer, v1, disputes, {id}, {step}
        ObjectNode d = disputes.get(parts[4]);
        if (d == null) {
            send(exchange, 404, "{\"code\": \"NOT_FOUND\", \"status\": 404}");
            return;
        }
        synchronized (d) {
            String step = parts[5];
            String status = d.get("status").asString();
            boolean already = step.equals("acceptance")
                    ? "ISSUER_ACCEPTED".equals(text(d, "closedReason"))
                    : status.equals("ARBITRATION") || "ARBITRATION".equals(text(d, "closedReason"));
            if (!already && !status.equals("REPRESENTED")) {
                send(exchange, 409, "{\"code\": \"INVALID_TRANSITION\", \"status\": 409}");
                return;
            }
            if (!already) {
                d.remove("respondBy");
                if (step.equals("acceptance")) {
                    close(d, "ACQUIRER_WON", "ISSUER_ACCEPTED");
                } else {
                    d.put("status", "ARBITRATION");
                }
                d.put("updatedAt", Instant.now().toString());
            }
            send(exchange, 200, JSON.writeValueAsString(d));
        }
    }

    /** What the acquirer or the operator would do at the network; returns the dispute as now. */
    ObjectNode represent(String networkId, String evidence) {
        ObjectNode d = disputes.get(networkId);
        d.put("status", "REPRESENTED");
        d.put("evidence", evidence);
        d.put("representedAt", Instant.now().toString());
        d.put("respondBy", Instant.now().plusSeconds(864_000).toString());
        d.put("updatedAt", Instant.now().toString());
        return d.deepCopy();
    }

    static void close(ObjectNode d, String outcome, String reason) {
        d.put("status", "CLOSED");
        d.put("outcome", outcome);
        d.put("closedReason", reason);
        d.put("closedAt", Instant.now().toString());
        d.remove("respondBy");
        d.put("updatedAt", Instant.now().toString());
    }

    private static String text(JsonNode node, String field) {
        return node.has(field) ? node.get(field).asString() : null;
    }

    private static void send(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders()
                .add("Content-Type", status >= 400 ? "application/problem+json" : "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
