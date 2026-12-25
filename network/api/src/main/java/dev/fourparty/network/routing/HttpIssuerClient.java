package dev.fourparty.network.routing;

import dev.fourparty.network.registry.RegistryService.IssuerConnection;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.java11.instrument.binder.jdk.MicrometerHttpClient;
import io.micrometer.observation.ObservationRegistry;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The issuer interface over HTTP, with the routing timeout on every call (ADR 0023). */
@Component
public class HttpIssuerClient implements IssuerClient {

    private static final Logger log = LoggerFactory.getLogger(HttpIssuerClient.class);

    /** Applying a whole clearing batch can take longer than one authorization. */
    private static final Duration BATCH_TIMEOUT = Duration.ofSeconds(30);

    private final HttpClient http;
    private final RoutingProperties properties;
    private final JsonMapper json;
    private final Clock clock;

    public HttpIssuerClient(
            RoutingProperties properties,
            JsonMapper json,
            Clock clock,
            ObservationRegistry observations,
            MeterRegistry meters) {
        this.properties = properties;
        this.json = json;
        this.clock = clock;
        this.http = observed(
                HttpClient.newBuilder()
                        .connectTimeout(properties.issuerTimeout())
                        .build(),
                observations,
                meters);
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
    public Optional<IssuerAnswer> authorize(
            IssuerConnection issuer, String messageId, String acquirerCode, AuthorizationRequest r) {
        Map<String, Object> body = message(messageId, acquirerCode, r);
        return post(issuer, "/v1/authorizations", body, messageId).flatMap(answer -> {
            // Anything malformed is no answer (91 and a reversal), never a stored half-answer (C2 review).
            JsonNode code = answer.get("responseCode");
            if (code == null || !code.isString() || !code.asString().matches("^[0-9A-Z]{2}$")) {
                return Optional.empty();
            }
            JsonNode authNode = answer.get("authorizationCode");
            String authCode = authNode == null || authNode.isNull() ? null : authNode.asString();
            boolean approved = code.asString().equals("00");
            boolean authCodeValid = authCode != null && authCode.matches("^[0-9A-Z]{6}$");
            if (approved != authCodeValid || (!approved && authCode != null)) {
                return Optional.empty();
            }
            return Optional.of(new IssuerAnswer(code.asString(), authCode));
        });
    }

    @Override
    public boolean reverse(IssuerConnection issuer, String messageId, String originalMessageId, String reason) {
        Map<String, Object> body = Map.of(
                "messageId", messageId,
                "originalMessageId", originalMessageId,
                "reason", reason,
                "transmittedAt", dev.fourparty.network.web.ApiTime.format(clock.instant()));
        return post(issuer, "/v1/reversals", body, messageId).isPresent();
    }

    @Override
    public boolean applyClearing(IssuerConnection issuer, String batchId, List<ClearingRecord> records) {
        List<Map<String, Object>> lines = records.stream()
                .map(r -> {
                    Map<String, Object> line = new LinkedHashMap<>();
                    line.put("clearingId", r.clearingId());
                    line.put("originalMessageId", r.originalMessageId());
                    line.put("authorizationCode", r.authorizationCode());
                    line.put("amount", Map.of("amountMinor", r.amountMinor(), "currency", r.currency()));
                    line.put("acquirerId", r.acquirerCode());
                    line.put("merchant", Map.of("name", r.merchantName(), "mcc", r.mcc()));
                    line.put("clearedAt", dev.fourparty.network.web.ApiTime.format(r.clearedAt()));
                    line.put("type", r.type());
                    return line;
                })
                .toList();
        Map<String, Object> body = Map.of("batchId", batchId, "records", lines);
        return post(issuer, "/v1/clearing-batches", body, batchId, BATCH_TIMEOUT)
                .filter(answer -> answer.has("batchId")
                        && batchId.equals(answer.get("batchId").asString()))
                .isPresent();
    }

    @Override
    public boolean deliverSettlementReport(IssuerConnection issuer, String reportId, Object report) {
        return post(issuer, "/v1/settlement-reports", report, reportId, BATCH_TIMEOUT)
                .filter(answer -> answer.has("reportId")
                        && reportId.equals(answer.get("reportId").asString()))
                .isPresent();
    }

    @Override
    public boolean deliverDisputeUpdate(IssuerConnection issuer, String updateId, Object update) {
        return post(issuer, "/v1/dispute-updates", update, updateId, BATCH_TIMEOUT)
                .filter(answer -> answer.has("updateId")
                        && updateId.equals(answer.get("updateId").asString()))
                .isPresent();
    }

    /** The authorization message as the issuer interface defines it, for an authorization or an advice. */
    private Map<String, Object> message(String messageId, String acquirerCode, AuthorizationRequest r) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("messageId", messageId);
        body.put("stan", r.stan());
        body.put("rrn", r.rrn());
        body.put("acquirerId", acquirerCode);
        body.put("pan", r.pan());
        body.put("expMonth", r.expMonth());
        body.put("expYear", r.expYear());
        if (r.cvv() != null) {
            body.put("cvv", r.cvv());
        }
        body.put("amount", Map.of("amountMinor", r.amountMinor(), "currency", r.currency()));
        body.put("entryMode", r.entryMode());
        if (r.tokenized()) {
            // The network checked the token belongs to this acquirer: the issuer can skip the CVV (ADR 0042).
            body.put("tokenized", true);
        }
        body.put(
                "merchant",
                Map.of(
                        "name",
                        r.merchantName(),
                        "mcc",
                        r.mcc(),
                        "city",
                        r.merchantCity(),
                        "country",
                        r.merchantCountry()));
        body.put("transmittedAt", dev.fourparty.network.web.ApiTime.format(clock.instant()));
        return body;
    }

    @Override
    public boolean advise(IssuerConnection issuer, Advice advice) {
        Map<String, Object> body = message(advice.messageId(), advice.acquirerCode(), advice.request());
        body.put("originalMessageId", advice.originalMessageId());
        body.put("authorizationCode", advice.authorizationCode());
        body.put("approvedAt", dev.fourparty.network.web.ApiTime.format(advice.approvedAt()));
        body.put("reason", "ISSUER_UNAVAILABLE");
        return post(issuer, "/v1/authorization-advices", body, advice.messageId())
                .filter(answer -> answer.has("messageId")
                        && advice.messageId().equals(answer.get("messageId").asString()))
                .isPresent();
    }

    private Optional<JsonNode> post(IssuerConnection issuer, String path, Map<String, Object> body, String messageId) {
        return post(issuer, path, body, messageId, properties.issuerTimeout());
    }

    private Optional<JsonNode> post(
            IssuerConnection issuer, String path, Object body, String messageId, Duration timeout) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(issuer.endpoint() + path))
                .timeout(timeout)
                .header("Authorization", "Bearer " + issuer.key())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                .build();
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                log.warn("Issuer {} answered {} to {} {}", issuer.code(), response.statusCode(), path, messageId);
                return Optional.empty();
            }
            return Optional.of(json.readTree(response.body()));
        } catch (IOException | RuntimeException e) {
            log.warn("No answer from issuer {} to {} {}: {}", issuer.code(), path, messageId, e.toString());
            return Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }
}
