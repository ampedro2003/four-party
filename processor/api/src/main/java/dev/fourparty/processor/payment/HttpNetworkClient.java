package dev.fourparty.processor.payment;

import dev.fourparty.processor.merchant.Merchant;
import dev.fourparty.processor.web.ApiTime;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.java11.instrument.binder.jdk.MicrometerHttpClient;
import io.micrometer.observation.ObservationRegistry;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Calls the network over HTTP with the processor's acquirer key (PR2 design). */
@Component
public class HttpNetworkClient implements NetworkClient {

    private static final Logger log = LoggerFactory.getLogger(HttpNetworkClient.class);

    private final NetworkProperties properties;
    private final JsonMapper json;
    private final Clock clock;
    private final HttpClient http;

    HttpNetworkClient(
            NetworkProperties properties,
            JsonMapper json,
            Clock clock,
            ObservationRegistry observations,
            MeterRegistry meters) {
        this.properties = properties;
        this.json = json;
        this.clock = clock;
        this.http = observed(
                HttpClient.newBuilder().connectTimeout(properties.timeout()).build(), observations, meters);
    }

    /**
     * Traced and timed (PL5, ADR 0039): each call is a span whose context goes out as {@code traceparent},
     * so one trace follows a payment across products. Metrics name the path with ids collapsed.
     */
    static HttpClient observed(HttpClient http, ObservationRegistry observations, MeterRegistry meters) {
        return MicrometerHttpClient.instrumentationBuilder(http, meters)
                .observationRegistry(observations)
                .uriMapper(request -> request.uri().getPath().replaceAll("/(?=[^/]{8,})[^/]*[0-9][^/]*", "/{id}"))
                .build();
    }

    @Override
    public Outcome authorize(String messageId, Merchant merchant, PaymentRequest r) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("messageId", messageId);
        body.put("stan", stan(messageId));
        body.put("rrn", rrn(messageId));
        body.put("pan", r.cardNumber());
        body.put("expMonth", r.expMonth());
        body.put("expYear", r.expYear());
        if (r.cvv() != null) {
            body.put("cvv", r.cvv());
        }
        body.put("amount", Map.of("amountMinor", r.amountMinor(), "currency", r.currency()));
        body.put("entryMode", r.entryMode());
        body.put(
                "merchant",
                Map.of(
                        "name", merchant.name(),
                        "mcc", merchant.mcc(),
                        "city", merchant.city(),
                        "country", merchant.country()));
        body.put("transmittedAt", ApiTime.format(clock.instant()));
        Reply reply = post("/v1/authorizations", body, messageId);
        if (reply.status() >= 400 && reply.status() < 500) {
            // The network refused the message itself: a configuration or contract problem, not a
            // possible authorization. Nothing to reverse.
            log.error("Network refused authorization {} with {}", messageId, reply.status());
            return new Rejected(reply.status());
        }
        if (reply.body().isEmpty()) {
            return new Unknown();
        }
        JsonNode answer = reply.body().get();
        // Anything malformed counts as no answer: the payment fails and is reversed (ADR 0025).
        JsonNode code = answer.get("responseCode");
        if (code == null || !code.isString() || !code.asString().matches("^[0-9A-Z]{2}$")) {
            return new Unknown();
        }
        JsonNode authNode = answer.get("authorizationCode");
        String authCode = authNode == null || authNode.isNull() ? null : authNode.asString();
        boolean approved = code.asString().equals("00");
        if (approved != (authCode != null && authCode.matches("^[0-9A-Z]{6}$")) || (!approved && authCode != null)) {
            return new Unknown();
        }
        return new Answered(code.asString(), authCode);
    }

    @Override
    public boolean reverse(String messageId, String originalMessageId, String reason) {
        Map<String, Object> body = Map.of(
                "messageId", messageId,
                "originalMessageId", originalMessageId,
                "reason", reason,
                "transmittedAt", ApiTime.format(clock.instant()));
        Reply reply = post("/v1/reversals", body, messageId);
        if (reply.status() >= 400 && reply.status() < 500) {
            // Permanent until someone fixes the key or the message: loud, and retried with backoff.
            log.error("Network refused reversal {} with {}: needs attention", messageId, reply.status());
        }
        return reply.body()
                .map(answer -> answer.path("responseCode").asString("").equals("00"))
                .orElse(false);
    }

    @Override
    public ClearingOutcome submitClearing(String batchId, List<ClearingRecord> records) {
        Map<String, Object> body = Map.of(
                "batchId",
                batchId,
                "records",
                records.stream()
                        .map(r -> {
                            Map<String, Object> record = new java.util.LinkedHashMap<>();
                            record.put("recordId", r.recordId());
                            record.put("originalMessageId", r.originalMessageId());
                            record.put("amount", Map.of("amountMinor", r.amountMinor(), "currency", r.currency()));
                            record.put("type", r.refund() ? "REFUND" : "SALE");
                            return record;
                        })
                        .toList());
        Reply reply = send(post("/v1/clearing-batches", body).timeout(properties.clearingTimeout()), batchId);
        if (reply.status() >= 400 && reply.status() < 500) {
            log.error("ALERT: network refused clearing batch {} with {}", batchId, reply.status());
            return new ClearingRefused(reply.status());
        }
        if (reply.body().isEmpty()) {
            return new ClearingUnknown();
        }
        try {
            JsonNode answer = reply.body().get();
            List<RecordResult> results = new ArrayList<>();
            for (JsonNode r : answer.get("records")) {
                results.add(new RecordResult(
                        r.get("recordId").asString(),
                        r.get("status").asString(),
                        text(r, "clearingId"),
                        text(r, "reason")));
            }
            if (!answer.get("batchId").asString().equals(batchId) || results.size() != records.size()) {
                log.error("Clearing answer for {} doesn't match the batch; treating it as no answer", batchId);
                return new ClearingUnknown();
            }
            return new ClearingAnswered(results);
        } catch (RuntimeException e) {
            log.error("Malformed clearing answer for {}", batchId, e);
            return new ClearingUnknown();
        }
    }

    @Override
    public Optional<ReportPage> settlementReports(String cursor) {
        String query =
                "?limit=50" + (cursor == null ? "" : "&cursor=" + URLEncoder.encode(cursor, StandardCharsets.UTF_8));
        Reply reply = send(get("/v1/settlement-reports" + query), "settlement-reports");
        return reply.body().flatMap(page -> {
            try {
                List<String> ids = new ArrayList<>();
                for (JsonNode r : page.get("data")) {
                    ids.add(r.get("reportId").asString());
                }
                return Optional.of(new ReportPage(ids, text(page, "nextCursor")));
            } catch (RuntimeException e) {
                log.error("Malformed settlement report list", e);
                return Optional.empty();
            }
        });
    }

    @Override
    public Optional<SettlementReport> settlementReport(String reportId) {
        Reply reply =
                send(get("/v1/settlement-reports/" + URLEncoder.encode(reportId, StandardCharsets.UTF_8)), reportId);
        return reply.body().flatMap(r -> {
            try {
                List<SettlementLine> lines = new ArrayList<>();
                for (JsonNode l : r.get("lines")) {
                    lines.add(new SettlementLine(
                            l.get("clearingId").asString(),
                            l.get("recordId").asString(),
                            l.get("originalMessageId").asString(),
                            l.get("amount").get("amountMinor").asLong(),
                            l.get("amount").get("currency").asString(),
                            l.get("interchange").get("amountMinor").asLong(),
                            l.get("schemeFee").get("amountMinor").asLong(),
                            l.has("type") ? l.get("type").asString() : "SALE",
                            text(l, "disputeId")));
                }
                return Optional.of(new SettlementReport(
                        r.get("reportId").asString(),
                        r.get("cycleId").asString(),
                        LocalDate.parse(r.get("businessDate").asString()),
                        r.get("currency").asString(),
                        r.get("rates").get("interchangeBps").asInt(),
                        r.get("rates").get("schemeFeeBps").asInt(),
                        r.get("recordCount").asInt(),
                        r.get("gross").get("amountMinor").asLong(),
                        r.get("interchange").get("amountMinor").asLong(),
                        r.get("schemeFees").get("amountMinor").asLong(),
                        r.get("net").get("amountMinor").asLong(),
                        r.get("direction").asString(),
                        List.copyOf(lines)));
            } catch (RuntimeException e) {
                log.error("Malformed settlement report {}", reportId, e);
                return Optional.empty();
            }
        });
    }

    @Override
    public Optional<DisputeChanges> disputeChanges(long after, int limit) {
        Reply reply = send(get("/v1/disputes?after=" + after + "&limit=" + limit), "disputes");
        return reply.body().flatMap(page -> {
            try {
                List<NetworkDispute> disputes = new ArrayList<>();
                for (JsonNode d : page.get("data")) {
                    disputes.add(dispute(d));
                }
                return Optional.of(new DisputeChanges(
                        List.copyOf(disputes), page.get("nextAfter").asLong()));
            } catch (RuntimeException e) {
                log.error("Malformed dispute changes after {}", after, e);
                return Optional.empty();
            }
        });
    }

    @Override
    public DisputeAnswer acceptDispute(String disputeId) {
        // No body: the network's acceptance takes none.
        return answer(
                HttpRequest.newBuilder(URI.create(properties.url() + "/v1/disputes/"
                                + URLEncoder.encode(disputeId, StandardCharsets.UTF_8) + "/acceptance"))
                        .timeout(properties.timeout())
                        .header("Authorization", "Bearer " + properties.key())
                        .POST(HttpRequest.BodyPublishers.noBody()),
                disputeId);
    }

    @Override
    public DisputeAnswer representDispute(String disputeId, String evidence) {
        return answer(
                post(
                        "/v1/disputes/" + URLEncoder.encode(disputeId, StandardCharsets.UTF_8) + "/representment",
                        Map.of("evidence", evidence)),
                disputeId);
    }

    @Override
    public Optional<NetworkToken> provisionToken(String requestId, String pan, int expMonth, int expYear) {
        HttpRequest request = post(
                        "/v1/network-tokens",
                        Map.of("requestId", requestId, "pan", pan, "expMonth", expMonth, "expYear", expYear))
                .build();
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200 && response.statusCode() != 201) {
                log.warn("Network answered {} to a token request {}", response.statusCode(), requestId);
                return Optional.empty();
            }
            JsonNode t = json.readTree(response.body());
            return Optional.of(new NetworkToken(
                    t.get("id").asString(),
                    t.get("token").asString(),
                    t.get("last4").asString(),
                    t.get("expMonth").asInt(),
                    t.get("expYear").asInt()));
        } catch (IOException | RuntimeException e) {
            log.warn("No usable answer from the network to token request {}: {}", requestId, e.toString());
            return Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }

    @Override
    public boolean deleteToken(String tokenId) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(
                        properties.url() + "/v1/network-tokens/" + URLEncoder.encode(tokenId, StandardCharsets.UTF_8)))
                .timeout(properties.timeout())
                .header("Authorization", "Bearer " + properties.key())
                .DELETE()
                .build();
        try {
            int status =
                    http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
            if (status == 404) {
                // The network has no such token of ours: it pays for nothing, which is what deleting wants.
                log.warn("Network doesn't know token {}; counting it as deleted", tokenId);
                return true;
            }
            if (status != 200) {
                log.warn("Network answered {} to deleting token {}", status, tokenId);
            }
            return status == 200;
        } catch (IOException | RuntimeException e) {
            log.warn("No answer from the network to deleting token {}: {}", tokenId, e.toString());
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Like {@link #send}, but keeps a 4xx's problem code: the merchant is told why the network refused. */
    private DisputeAnswer answer(HttpRequest.Builder builder, String disputeId) {
        HttpRequest request = builder.build();
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            int status = response.statusCode();
            if (status == 200) {
                return new DisputeDone(dispute(json.readTree(response.body())));
            }
            if (status >= 400 && status < 500) {
                String code = null;
                try {
                    code = text(json.readTree(response.body()), "code");
                } catch (RuntimeException e) {
                    // no readable problem
                }
                // Only the network's own refusal of the answer is final; anything else (401, 404, 429,
                // a stray 4xx without its problem code) means "not answered": the merchant tries again.
                if (code == null || !(status == 409 || status == 422)) {
                    log.error(
                            "ALERT: network answered {} to {} for dispute {} without refusing it",
                            status,
                            request.uri().getPath(),
                            disputeId);
                    return new DisputeUnavailable();
                }
                log.warn(
                        "Network refused {} for dispute {}: {} {}",
                        request.uri().getPath(),
                        disputeId,
                        status,
                        code);
                return new DisputeRefused(status, code);
            }
            log.warn("Network answered {} to {}", status, request.uri().getPath());
            return new DisputeUnavailable();
        } catch (IOException | RuntimeException e) {
            log.warn("No answer from the network to {}: {}", request.uri().getPath(), e.toString());
            return new DisputeUnavailable();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new DisputeUnavailable();
        }
    }

    /** issuer-api.yaml {@code Dispute}, as an acquirer sees it. */
    public static NetworkDispute dispute(JsonNode d) {
        String respondBy = text(d, "respondBy");
        return new NetworkDispute(
                d.get("id").asString(),
                d.get("originalMessageId").asString(),
                d.get("amount").get("amountMinor").asLong(),
                d.get("amount").get("currency").asString(),
                d.get("reasonCode").asString(),
                text(d, "note"),
                d.get("status").asString(),
                text(d, "evidence"),
                text(d, "outcome"),
                text(d, "closedReason"),
                respondBy == null ? null : java.time.Instant.parse(respondBy),
                d.get("sequence").asLong(),
                java.time.Instant.parse(d.get("createdAt").asString()));
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asString();
    }

    /** The HTTP status (0 if none came) and the JSON body of a 200. */
    private record Reply(int status, Optional<JsonNode> body) {}

    private HttpRequest.Builder post(String path, Map<String, Object> body) {
        return HttpRequest.newBuilder(URI.create(properties.url() + path))
                .timeout(properties.timeout())
                .header("Authorization", "Bearer " + properties.key())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
    }

    private HttpRequest.Builder get(String pathAndQuery) {
        return HttpRequest.newBuilder(URI.create(properties.url() + pathAndQuery))
                .timeout(properties.timeout())
                .header("Authorization", "Bearer " + properties.key())
                .GET();
    }

    private Reply post(String path, Map<String, Object> body, String messageId) {
        return send(post(path, body), messageId);
    }

    private Reply send(HttpRequest.Builder builder, String messageId) {
        HttpRequest request = builder.build();
        String path = request.uri().getPath();
        try {
            HttpResponse<String> response = sendOnce(request, path, messageId);
            if (response.statusCode() != 200) {
                log.warn("Network answered {} to {} {}", response.statusCode(), path, messageId);
                return new Reply(response.statusCode(), Optional.empty());
            }
            return new Reply(200, Optional.of(json.readTree(response.body())));
        } catch (IOException | RuntimeException e) {
            log.warn("No answer from the network to {} {}: {}", path, messageId, e.toString());
            return new Reply(0, Optional.empty());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Reply(0, Optional.empty());
        }
    }

    /**
     * One call, sent again once if the connection failed without a timeout: a pooled keep-alive
     * connection to a network pod that is shutting down (a rolling deploy, ADR 0038) is reset under
     * the next request. Every call here is safe to resend (acquirer.yaml: same message id, same
     * answer, never a second hold), so the resend can only make the answer arrive. A timeout is not
     * resent here: the payment's own timeout handling decides.
     */
    private HttpResponse<String> sendOnce(HttpRequest request, String path, String messageId)
            throws IOException, InterruptedException {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (HttpTimeoutException e) {
            throw e;
        } catch (IOException e) {
            log.info("Connection to the network failed on {} {} ({}); sending it again", path, messageId, e.toString());
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }

    /** Six digits derived from the message id: stable across resends of the same payment. */
    static String stan(String messageId) {
        return String.format("%06d", Math.floorMod(messageId.hashCode(), 1_000_000));
    }

    static String rrn(String messageId) {
        return String.format(
                "%012d", Math.floorMod((long) messageId.hashCode() * 31 + messageId.length(), 1_000_000_000_000L));
    }
}
