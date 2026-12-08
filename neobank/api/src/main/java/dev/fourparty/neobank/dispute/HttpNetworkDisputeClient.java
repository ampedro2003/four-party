package dev.fourparty.neobank.dispute;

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

    HttpNetworkDisputeClient(DisputeProperties properties, JsonMapper json) {
        this.properties = properties;
        this.json = json;
        this.http = HttpClient.newBuilder().connectTimeout(properties.timeout()).build();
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
            if (status >= 400 && status < 500 && status != 401 && status != 408 && status != 429) {
                JsonNode problem = json.readTree(response.body());
                String code = problem.has("code") ? problem.get("code").asString() : "HTTP_" + status;
                return new Answer.Refused(status, code);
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
