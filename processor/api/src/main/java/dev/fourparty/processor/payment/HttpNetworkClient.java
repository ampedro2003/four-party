package dev.fourparty.processor.payment;

import dev.fourparty.processor.merchant.Merchant;
import dev.fourparty.processor.web.ApiTime;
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

/** Calls the network over HTTP with the processor's acquirer key (PR2 design). */
@Component
class HttpNetworkClient implements NetworkClient {

    private static final Logger log = LoggerFactory.getLogger(HttpNetworkClient.class);

    private final NetworkProperties properties;
    private final JsonMapper json;
    private final Clock clock;
    private final HttpClient http;

    HttpNetworkClient(NetworkProperties properties, JsonMapper json, Clock clock) {
        this.properties = properties;
        this.json = json;
        this.clock = clock;
        this.http = HttpClient.newBuilder().connectTimeout(properties.timeout()).build();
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

    /** The HTTP status (0 if none came) and the JSON body of a 200. */
    private record Reply(int status, Optional<JsonNode> body) {}

    private Reply post(String path, Map<String, Object> body, String messageId) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(properties.url() + path))
                .timeout(properties.timeout())
                .header("Authorization", "Bearer " + properties.key())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                .build();
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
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

    /** Six digits derived from the message id: stable across resends of the same payment. */
    static String stan(String messageId) {
        return String.format("%06d", Math.floorMod(messageId.hashCode(), 1_000_000));
    }

    static String rrn(String messageId) {
        return String.format(
                "%012d", Math.floorMod((long) messageId.hashCode() * 31 + messageId.length(), 1_000_000_000_000L));
    }
}
