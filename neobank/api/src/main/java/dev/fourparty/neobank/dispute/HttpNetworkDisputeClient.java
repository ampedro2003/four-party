package dev.fourparty.neobank.dispute;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.java11.instrument.binder.jdk.MicrometerHttpClient;
import io.micrometer.observation.ObservationRegistry;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The network's issuer API over HTTP, with our network key. */
@Component
class HttpNetworkDisputeClient implements NetworkDisputeClient {

    private static final Logger log = LoggerFactory.getLogger(HttpNetworkDisputeClient.class);

    private final DisputeProperties properties;
    private final JsonMapper json;
    private final HttpClient http;

    HttpNetworkDisputeClient(
            DisputeProperties properties, JsonMapper json, ObservationRegistry observations, MeterRegistry meters) {
        this.properties = properties;
        this.json = json;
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
    public Answer file(
            String issuerDisputeId,
            String originalMessageId,
            long amountMinor,
            String currency,
            String reasonCode,
            String note) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("issuerDisputeId", issuerDisputeId);
        body.put("originalMessageId", originalMessageId);
        body.put("amount", Map.of("amountMinor", amountMinor, "currency", currency));
        body.put("reasonCode", reasonCode);
        if (note != null) {
            body.put("note", note);
        }
        return post("/issuer/v1/disputes", json.writeValueAsString(body));
    }

    @Override
    public Answer accept(String networkId) {
        return post("/issuer/v1/disputes/" + networkId + "/acceptance", null);
    }

    @Override
    public Answer escalate(String networkId) {
        return post("/issuer/v1/disputes/" + networkId + "/escalation", null);
    }

    private JsonNode readOrNull(String body) {
        try {
            return json.readTree(body);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private Answer post(String path, String body) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(properties.networkUrl() + path))
                .timeout(properties.timeout())
                .header("Authorization", "Bearer " + properties.networkKey());
        if (body == null) {
            request.POST(HttpRequest.BodyPublishers.noBody());
        } else {
            request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        }
        try {
            HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            int status = response.statusCode();
            if (status >= 200 && status < 300) {
                return new Answer.Done(parse(json.readTree(response.body())));
            }
            // Only the network's own refusals are final (400, 409, 422 with its problem code). Anything
            // else (a 404 from a proxy, a misrouted URL) would wrongly reject a dispute the network may
            // hold: it is retried, with an alert (N6 reviews).
            if (status == 400 || status == 409 || status == 422) {
                JsonNode problem = readOrNull(response.body());
                if (problem != null && problem.has("code")) {
                    return new Answer.Refused(status, problem.get("code").asString());
                }
            }
            if (status >= 400 && status < 500) {
                log.error("ALERT: the network answered {} to {}; is the network URL right?", status, path);
            }
            log.warn("The network answered {} to {}", status, path);
            return new Answer.Unavailable("HTTP " + status);
        } catch (IOException | RuntimeException e) {
            log.warn("No answer from the network to {}: {}", path, e.toString());
            return new Answer.Unavailable(e.toString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Answer.Unavailable("interrupted");
        }
    }

    /** issuer-api.yaml {@code Dispute}, as the issuer sees it. */
    static NetworkDispute parse(JsonNode d) {
        return new NetworkDispute(
                d.get("id").asString(),
                text(d, "issuerDisputeId"),
                d.get("status").asString(),
                text(d, "evidence"),
                text(d, "outcome"),
                text(d, "closedReason"),
                d.has("respondBy") ? Instant.parse(d.get("respondBy").asString()) : null,
                Instant.parse(d.get("updatedAt").asString()));
    }

    private static String text(JsonNode node, String field) {
        return node.has(field) && !node.get(field).isNull() ? node.get(field).asString() : null;
    }
}
