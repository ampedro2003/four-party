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
import java.util.UUID;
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

    public record Received(String path, JsonNode body, String authorization, String traceparent) {}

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
        server.createContext("/acquirer/v1/clearing-batches", this::clear);
        server.createContext("/acquirer/v1/settlement-reports", this::reports);
        server.createContext("/acquirer/v1/disputes", this::disputes);
        server.createContext("/acquirer/v1/network-tokens", this::tokens);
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
        clearingMode = ClearingMode.ANSWER;
        rejections.clear();
        batchAnswers.clear();
        disputeMode = DisputeMode.ANSWER;
        tokensDown = false;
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
        String pan = body.get("pan").asString();
        if (pan.startsWith("499999") && !liveTokens.containsKey(pan)) {
            send(exchange, 200, "{\"messageId\": \"%s\", \"responseCode\": \"14\"}".formatted(id));
            return;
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

    // --- Network tokens (ADR 0042), as the network issues them.

    /** When true, the token endpoints answer 500: a card can't be saved. */
    public volatile boolean tokensDown = false;

    /** Token requests by request id, and the tokens that still pay (token number → token id). */
    private final ConcurrentHashMap<String, String> tokenAnswers = new ConcurrentHashMap<>();

    private final ConcurrentHashMap<String, String> liveTokens = new ConcurrentHashMap<>();

    public List<Received> tokenRequests() {
        return received.stream()
                .filter(r -> r.path().contains("network-tokens"))
                .toList();
    }

    private void tokens(HttpExchange exchange) throws IOException {
        JsonNode body = read(exchange);
        if (tokensDown) {
            send(exchange, 500, "{}");
            return;
        }
        if (exchange.getRequestMethod().equals("DELETE")) {
            String tokenId = exchange.getRequestURI().getPath().replaceAll(".*/", "");
            liveTokens.values().removeIf(tokenId::equals);
            send(exchange, 200, """
                    {"id": "%s", "token": "4999990000000000", "last4": "0000", "expMonth": 12, "expYear": 2029,
                     "status": "DELETED", "createdAt": "2026-12-09T10:00:00Z"}
                    """.formatted(tokenId));
            return;
        }
        String requestId = body.get("requestId").asString();
        boolean replay = tokenAnswers.containsKey(requestId);
        String answer = tokenAnswers.computeIfAbsent(requestId, r -> {
            String pan = body.get("pan").asString();
            String last4 = pan.substring(pan.length() - 4);
            String token = luhnToken(String.format("499999%05d", Math.floorMod(r.hashCode(), 100_000)), last4);
            String tokenId = "ntk_"
                    + UUID.randomUUID()
                            .toString()
                            .replace("-", "")
                            .substring(0, 26)
                            .toUpperCase();
            liveTokens.put(token, tokenId);
            return """
                    {"id": "%s", "token": "%s", "last4": "%s", "expMonth": %d, "expYear": %d, "status": "ACTIVE",
                     "createdAt": "2026-12-09T10:00:00Z"}
                    """.formatted(
                            tokenId,
                            token,
                            last4,
                            body.get("expMonth").asInt(),
                            body.get("expYear").asInt());
        });
        send(exchange, replay ? 200 : 201, answer);
    }

    private static String luhnToken(String first11, String last4) {
        for (int d = 0; d < 10; d++) {
            String candidate = first11 + d + last4;
            if (dev.fourparty.processor.payment.PaymentController.luhn(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException();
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

    // --- Clearing (ADR 0028) and settlement reports (ADR 0029), as the network does them.

    public enum ClearingMode {
        ANSWER,
        /** 500: no answer; the processor must send the same batch again. */
        ERROR,
        /** 401: the network refuses our key. */
        REFUSE_401,
        /** 422: the network refuses the batch's content. */
        REFUSE_422,
        /** The batch is applied, but the answer is lost (500). */
        LOST_ANSWER
    }

    public volatile ClearingMode clearingMode = ClearingMode.ANSWER;

    /** Records (by recordId) to reject, with the reason. */
    public final ConcurrentHashMap<String, String> rejections = new ConcurrentHashMap<>();

    /** A record the network accepted. Kept across reset(), as the network keeps them. */
    public record Accepted(
            String clearingId,
            String recordId,
            String originalMessageId,
            long amountMinor,
            String currency,
            boolean refund) {

        public Accepted(
                String clearingId, String recordId, String originalMessageId, long amountMinor, String currency) {
            this(clearingId, recordId, originalMessageId, amountMinor, currency, false);
        }
    }

    public final List<Accepted> accepted = new CopyOnWriteArrayList<>();
    private final ConcurrentHashMap<String, String> batchAnswers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> clearingByRecord = new ConcurrentHashMap<>();
    private final List<String> settled = new CopyOnWriteArrayList<>();
    /** Reports, newest last, as the network serves them (newest first). */
    private final List<JsonNode> reports = new CopyOnWriteArrayList<>();

    public List<Received> clearingBatches() {
        return received.stream()
                .filter(r -> r.path().endsWith("clearing-batches"))
                .toList();
    }

    private synchronized void clear(HttpExchange exchange) throws IOException {
        JsonNode body = read(exchange);
        switch (clearingMode) {
            case ERROR -> {
                send(exchange, 500, "{}");
                return;
            }
            case REFUSE_401 -> {
                send(exchange, 401, "{}");
                return;
            }
            case REFUSE_422 -> {
                send(exchange, 422, "{}");
                return;
            }
            default -> {}
        }
        String batchId = body.get("batchId").asString();
        String stored = batchAnswers.get(batchId);
        if (stored != null) {
            send(exchange, 200, stored);
            return;
        }
        StringBuilder results = new StringBuilder();
        for (JsonNode record : body.get("records")) {
            String recordId = record.get("recordId").asString();
            String result;
            String earlier = clearingByRecord.get(recordId);
            if (earlier != null) {
                result =
                        "{\"recordId\": \"%s\", \"status\": \"REJECTED\", \"reason\": \"DUPLICATE_RECORD\", \"clearingId\": \"%s\"}"
                                .formatted(recordId, earlier);
            } else if (rejections.containsKey(recordId)) {
                result = "{\"recordId\": \"%s\", \"status\": \"REJECTED\", \"reason\": \"%s\"}"
                        .formatted(recordId, rejections.get(recordId));
            } else {
                String clearingId = id("clr");
                clearingByRecord.put(recordId, clearingId);
                accepted.add(new Accepted(
                        clearingId,
                        recordId,
                        record.get("originalMessageId").asString(),
                        record.get("amount").get("amountMinor").asLong(),
                        record.get("amount").get("currency").asString(),
                        "REFUND".equals(record.path("type").asString(""))));
                result = "{\"recordId\": \"%s\", \"status\": \"ACCEPTED\", \"clearingId\": \"%s\"}"
                        .formatted(recordId, clearingId);
            }
            results.append(results.isEmpty() ? "" : ",").append(result);
        }
        String answer = "{\"batchId\": \"%s\", \"records\": [%s]}".formatted(batchId, results);
        batchAnswers.put(batchId, answer);
        if (clearingMode == ClearingMode.LOST_ANSWER) {
            send(exchange, 500, "{}");
            return;
        }
        send(exchange, 200, answer);
    }

    /**
     * Settles every accepted record and dispute step not settled before, in one report (20 bps
     * interchange, 2 bps fee; none on dispute steps, ADR 0036).
     */
    public synchronized String settleAll() {
        List<Accepted> due =
                accepted.stream().filter(a -> !settled.contains(a.clearingId())).toList();
        settled.addAll(due.stream().map(Accepted::clearingId).toList());
        List<DisputeStep> steps = disputeSteps.stream()
                .filter(d -> !settled.contains(d.clearingId()))
                .toList();
        settled.addAll(steps.stream().map(DisputeStep::clearingId).toList());
        return report(due, steps, 0);
    }

    public synchronized String report(List<Accepted> records, long grossError) {
        return report(records, List.of(), grossError);
    }

    /** A report of exactly these records; {@code grossError} makes its gross disagree with its lines. */
    public synchronized String report(List<Accepted> records, List<DisputeStep> steps, long grossError) {
        String reportId = id("str");
        long gross = 0;
        long interchange = 0;
        long fees = 0;
        StringBuilder lines = new StringBuilder();
        for (Accepted a : records) {
            // A refund settles negative: its amount and interchange flow back, its fee is still charged (ADR 0033).
            long sign = a.refund() ? -1 : 1;
            long amount = sign * a.amountMinor();
            long i = sign * fee(a.amountMinor(), 20);
            long f = fee(a.amountMinor(), 2);
            gross += amount;
            interchange += i;
            fees += f;
            lines.append(lines.isEmpty() ? "" : ",").append("""
                            {"clearingId": "%s", "recordId": "%s", "originalMessageId": "%s", "type": "%s",
                             "amount": {"amountMinor": %d, "currency": "EUR"},
                             "interchange": {"amountMinor": %d, "currency": "EUR"},
                             "schemeFee": {"amountMinor": %d, "currency": "EUR"}}""".formatted(
                    a.clearingId(), a.recordId(), a.originalMessageId(), a.refund() ? "REFUND" : "SALE", amount, i, f));
        }
        for (DisputeStep d : steps) {
            gross += d.amountMinor();
            lines.append(lines.isEmpty() ? "" : ",").append("""
                            {"clearingId": "%s", "recordId": "%s", "originalMessageId": "%s", "type": "%s",
                             "disputeId": "%s",
                             "amount": {"amountMinor": %d, "currency": "EUR"},
                             "interchange": {"amountMinor": 0, "currency": "EUR"},
                             "schemeFee": {"amountMinor": 0, "currency": "EUR"}}""".formatted(
                            d.clearingId(),
                            d.disputeId() + "-" + d.type().toLowerCase(java.util.Locale.ROOT),
                            d.originalMessageId(),
                            d.type(),
                            d.disputeId(),
                            d.amountMinor()));
        }
        long net = gross - interchange - fees;
        String direction = net >= 0 ? "RECEIVE" : "PAY";
        reports.add(JSON.readTree("""
                {"reportId": "%s", "cycleId": "%s", "businessDate": "2026-12-07", "currency": "EUR",
                 "rates": {"interchangeBps": 20, "schemeFeeBps": 2}, "recordCount": %d,
                 "gross": {"amountMinor": %d, "currency": "EUR"},
                 "interchange": {"amountMinor": %d, "currency": "EUR"},
                 "schemeFees": {"amountMinor": %d, "currency": "EUR"},
                 "net": {"amountMinor": %d, "currency": "EUR"}, "direction": "%s", "lines": [%s]}
                """.formatted(
                        reportId,
                        id("stc"),
                        records.size() + steps.size(),
                        gross + grossError,
                        interchange,
                        fees,
                        Math.abs(net),
                        direction,
                        lines)));
        return reportId;
    }

    private static long fee(long amountMinor, int bps) {
        return (amountMinor * bps + 5000) / 10000;
    }

    private static String id(String prefix) {
        return dev.fourparty.processor.web.PublicId.encode(prefix, java.util.UUID.randomUUID());
    }

    private void reports(HttpExchange exchange) throws IOException {
        read(exchange);
        String path = exchange.getRequestURI().getPath();
        String prefix = "/acquirer/v1/settlement-reports";
        if (path.length() > prefix.length() + 1) {
            String id = path.substring(prefix.length() + 1);
            JsonNode found = reports.stream()
                    .filter(r -> r.get("reportId").asString().equals(id))
                    .findFirst()
                    .orElse(null);
            if (found == null) {
                send(exchange, 404, "{}");
            } else {
                send(exchange, 200, JSON.writeValueAsString(found));
            }
            return;
        }
        // Newest first, without lines; two per page, so paging is exercised.
        List<JsonNode> newestFirst = reports.reversed();
        String query = exchange.getRequestURI().getQuery();
        int from = query != null && query.contains("cursor=")
                ? Integer.parseInt(query.substring(query.indexOf("cursor=") + 7).split("&")[0])
                : 0;
        StringBuilder data = new StringBuilder();
        for (int i = from; i < Math.min(from + 2, newestFirst.size()); i++) {
            tools.jackson.databind.node.ObjectNode summary =
                    ((tools.jackson.databind.node.ObjectNode) newestFirst.get(i)).deepCopy();
            summary.remove("lines");
            data.append(data.isEmpty() ? "" : ",").append(JSON.writeValueAsString(summary));
        }
        String next = from + 2 < newestFirst.size() ? ", \"nextCursor\": \"" + (from + 2) + "\"" : "";
        send(exchange, 200, "{\"data\": [" + data + "]" + next + "}");
    }

    // --- Disputes (ADR 0036), as the network keeps them for this acquirer.

    public enum DisputeMode {
        ANSWER,
        /** 503 to everything: no answer. */
        DOWN,
        /** A merchant's answer reaches something that isn't the network: 404, no problem code. */
        MISROUTED
    }

    public volatile DisputeMode disputeMode = DisputeMode.ANSWER;

    /** A dispute step's money, settled at the next settleAll (signed as the acquirer sees it). */
    public record DisputeStep(
            String clearingId, String disputeId, String type, String originalMessageId, long amountMinor) {}

    public final List<DisputeStep> disputeSteps = new CopyOnWriteArrayList<>();
    private final ConcurrentHashMap<String, tools.jackson.databind.node.ObjectNode> disputesById =
            new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong sequence = new java.util.concurrent.atomic.AtomicLong();

    /** An issuer files a chargeback on our payment's authorization: the network's id for it. */
    public synchronized String fileDispute(String originalMessageId, long amountMinor) {
        String id = id("dsp");
        tools.jackson.databind.node.ObjectNode d = JSON.createObjectNode();
        d.put("id", id);
        d.put("issuerId", "CAIS");
        d.put("originalMessageId", originalMessageId);
        d.putObject("amount").put("amountMinor", amountMinor).put("currency", "EUR");
        d.put("reasonCode", "NOT_RECEIVED");
        d.put("note", "Never arrived");
        d.put("status", "OPEN");
        d.put(
                "respondBy",
                java.time.Instant.now().plus(java.time.Duration.ofDays(10)).toString());
        d.put("createdAt", java.time.Instant.now().toString());
        disputesById.put(id, d);
        step(d, "CHARGEBACK", -amountMinor);
        touch(d);
        return id;
    }

    public synchronized JsonNode dispute(String id) {
        return disputesById.get(id).deepCopy();
    }

    /** The issuer accepts the representment: the merchant wins. */
    public synchronized void issuerAccepts(String id) {
        close(disputesById.get(id), "ACQUIRER_WON", "ISSUER_ACCEPTED");
    }

    public synchronized void escalate(String id) {
        tools.jackson.databind.node.ObjectNode d = disputesById.get(id);
        d.put("status", "ARBITRATION");
        d.remove("respondBy");
        touch(d);
    }

    /** The operator rules; for the issuer, the amount is taken again. */
    public synchronized void rule(String id, boolean forIssuer) {
        tools.jackson.databind.node.ObjectNode d = disputesById.get(id);
        if (forIssuer) {
            step(d, "ARBITRATION", -d.get("amount").get("amountMinor").asLong());
        }
        close(d, forIssuer ? "ISSUER_WON" : "ACQUIRER_WON", "ARBITRATION");
    }

    private void close(tools.jackson.databind.node.ObjectNode d, String outcome, String reason) {
        d.put("status", "CLOSED");
        d.put("outcome", outcome);
        d.put("closedReason", reason);
        d.remove("respondBy");
        touch(d);
    }

    private void step(tools.jackson.databind.node.ObjectNode d, String type, long amountMinor) {
        disputeSteps.add(new DisputeStep(
                id("clr"),
                d.get("id").asString(),
                type,
                d.get("originalMessageId").asString(),
                amountMinor));
    }

    private void touch(tools.jackson.databind.node.ObjectNode d) {
        d.put("sequence", sequence.incrementAndGet());
        d.put("updatedAt", java.time.Instant.now().toString());
    }

    public List<Received> disputeAnswers() {
        return received.stream()
                .filter(r -> r.path().endsWith("acceptance") || r.path().endsWith("representment"))
                .toList();
    }

    private synchronized void disputes(HttpExchange exchange) throws IOException {
        JsonNode body = read(exchange);
        if (disputeMode == DisputeMode.DOWN) {
            send(exchange, 503, "{}");
            return;
        }
        if (disputeMode == DisputeMode.MISROUTED && exchange.getRequestMethod().equals("POST")) {
            send(exchange, 404, "{}");
            return;
        }
        String path = exchange.getRequestURI().getPath();
        String[] parts = path.split("/"); // "", acquirer, v1, disputes, {id}, {step}
        if (parts.length == 4) {
            String query = exchange.getRequestURI().getQuery();
            long after = query != null && query.contains("after=")
                    ? Long.parseLong(
                            query.substring(query.indexOf("after=") + 6).split("&")[0])
                    : 0;
            List<tools.jackson.databind.node.ObjectNode> changed = disputesById.values().stream()
                    .filter(d -> d.get("sequence").asLong() > after)
                    .sorted(java.util.Comparator.comparingLong(
                            d -> d.get("sequence").asLong()))
                    .toList();
            long next = changed.isEmpty()
                    ? after
                    : changed.getLast().get("sequence").asLong();
            send(exchange, 200, "{\"data\": " + JSON.writeValueAsString(changed) + ", \"nextAfter\": " + next + "}");
            return;
        }
        tools.jackson.databind.node.ObjectNode d = disputesById.get(parts[4]);
        if (d == null) {
            send(exchange, 404, "{\"code\": \"NOT_FOUND\", \"status\": 404}");
            return;
        }
        String status = d.get("status").asString();
        String conflict = "{\"code\": \"INVALID_TRANSITION\", \"status\": 409}";
        if (parts.length == 5) {
            send(exchange, 200, JSON.writeValueAsString(d));
        } else if (parts[5].equals("acceptance")) {
            if (status.equals("OPEN")) {
                close(d, "ISSUER_WON", "ACQUIRER_ACCEPTED");
            } else if (!"ACQUIRER_ACCEPTED".equals(d.path("closedReason").asString(""))) {
                send(exchange, 409, conflict);
                return;
            }
            send(exchange, 200, JSON.writeValueAsString(d));
        } else {
            String evidence = body.get("evidence").asString();
            if (status.equals("OPEN")) {
                d.put("status", "REPRESENTED");
                d.put("evidence", evidence);
                d.put(
                        "respondBy",
                        java.time.Instant.now()
                                .plus(java.time.Duration.ofDays(10))
                                .toString());
                step(d, "REPRESENTMENT", d.get("amount").get("amountMinor").asLong());
                touch(d);
            } else if (!evidence.equals(d.path("evidence").asString(""))) {
                send(exchange, 409, conflict);
                return;
            }
            send(exchange, 200, JSON.writeValueAsString(d));
        }
    }

    private JsonNode read(HttpExchange exchange) throws IOException {
        String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        boolean get = !exchange.getRequestMethod().equals("POST");
        SimpleRequest.Builder request = new SimpleRequest.Builder(
                Request.Method.valueOf(exchange.getRequestMethod()),
                exchange.getRequestURI().getPath());
        if (!get && !raw.isEmpty()) {
            request.withBody(raw);
        }
        String query = exchange.getRequestURI().getQuery();
        if (query != null) {
            for (String pair : query.split("&")) {
                String[] kv = pair.split("=", 2);
                request.withQueryParam(kv[0], kv.length > 1 ? kv[1] : "");
            }
        }
        exchange.getRequestHeaders().forEach((name, values) -> request.withHeader(name, values));
        SPEC.validateRequest(request.build()).getMessages().stream()
                .filter(m -> m.getLevel() == ValidationReport.Level.ERROR)
                .forEach(m -> specViolations.add(m.getKey() + ": " + m.getMessage()));
        JsonNode body = get || raw.isEmpty() ? JSON.createObjectNode() : JSON.readTree(raw);
        received.add(new Received(
                exchange.getRequestURI().getPath(),
                body,
                exchange.getRequestHeaders().getFirst("Authorization"),
                exchange.getRequestHeaders().getFirst("traceparent")));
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
