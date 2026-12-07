package dev.fourparty.network.routing;

import dev.fourparty.network.registry.RegistryService.IssuerConnection;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.util.LinkedHashMap;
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

    private final HttpClient http;
    private final RoutingProperties properties;
    private final JsonMapper json;
    private final Clock clock;

    public HttpIssuerClient(RoutingProperties properties, JsonMapper json, Clock clock) {
        this.properties = properties;
        this.json = json;
        this.clock = clock;
        this.http = HttpClient.newBuilder()
                .connectTimeout(properties.issuerTimeout())
                .build();
    }

    @Override
    public Optional<IssuerAnswer> authorize(
            IssuerConnection issuer, String messageId, String acquirerCode, AuthorizationRequest r) {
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
        body.put("transmittedAt", clock.instant().toString());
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
                "transmittedAt", clock.instant().toString());
        return post(issuer, "/v1/reversals", body, messageId).isPresent();
    }

    private Optional<JsonNode> post(IssuerConnection issuer, String path, Map<String, Object> body, String messageId) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(issuer.endpoint() + path))
                .timeout(properties.issuerTimeout())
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
