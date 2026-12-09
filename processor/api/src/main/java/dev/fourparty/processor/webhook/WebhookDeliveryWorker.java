package dev.fourparty.processor.webhook;

import dev.fourparty.processor.web.ApiTime;
import dev.fourparty.processor.web.PublicId;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Sends webhook deliveries (ADR 0034): claim with a lease, POST outside any transaction, then mark
 * delivered on any 2xx, or try again with backoff until the last attempt fails. At least once: a
 * receiver may see an event twice (a lost 2xx) and must de-duplicate by its id.
 */
@Component
public class WebhookDeliveryWorker {

    private static final Logger log = LoggerFactory.getLogger(WebhookDeliveryWorker.class);
    private static final int BATCH = 20;

    private final WebhookRepository webhooks;
    private final WebhookProperties properties;
    private final TransactionTemplate transactions;
    private final JsonMapper json;
    private final Clock clock;
    private final HttpClient http;
    private final Duration lease;

    WebhookDeliveryWorker(
            WebhookRepository webhooks,
            WebhookProperties properties,
            PlatformTransactionManager transactionManager,
            JsonMapper json,
            Clock clock) {
        this.webhooks = webhooks;
        this.properties = properties;
        this.transactions = new TransactionTemplate(transactionManager);
        this.json = json;
        this.clock = clock;
        this.http = HttpClient.newBuilder()
                .connectTimeout(properties.timeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        // Longer than a whole batch can take, so no claim lapses while it is still being sent.
        this.lease = properties.timeout().multipliedBy(BATCH).plusSeconds(30);
    }

    /** The body every attempt of an event sends: the same bytes each time. */
    String body(String eventId, String type, String object, Instant createdAt) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("id", eventId);
        envelope.put("type", type);
        envelope.put("createdAt", ApiTime.format(createdAt));
        envelope.put("data", Map.of("object", json.readTree(object)));
        return json.writeValueAsString(envelope);
    }

    /** Sends every due delivery once. Returns how many were delivered. */
    public int runOnce() {
        Instant now = clock.instant();
        List<WebhookRepository.Due> due =
                transactions.execute(status -> webhooks.claimDue(now, now.plus(lease), BATCH));
        int delivered = 0;
        for (WebhookRepository.Due d : due) {
            if (!d.endpointEnabled()) {
                Instant at = clock.instant();
                transactions.executeWithoutResult(
                        status -> webhooks.finish(d, "FAILED", null, "endpoint disabled", at));
                continue;
            }
            Attempt attempt = send(d);
            Instant after = clock.instant();
            if (attempt.ok()) {
                transactions.executeWithoutResult(
                        status -> webhooks.finish(d, "DELIVERED", attempt.status(), null, after));
                delivered++;
            } else if (d.attempts() >= properties.maxAttempts()) {
                transactions.executeWithoutResult(
                        status -> webhooks.finish(d, "FAILED", attempt.status(), attempt.error(), after));
                log.error("Webhook delivery {} gave up after {} attempts: {}", d.id(), d.attempts(), attempt.error());
            } else {
                Duration backoff = backoff(d.attempts());
                transactions.executeWithoutResult(
                        status -> webhooks.retryAt(d, attempt.status(), attempt.error(), after.plus(backoff)));
                log.warn(
                        "Webhook delivery {} failed (attempt {}): {}; retrying in {}",
                        d.id(),
                        d.attempts(),
                        attempt.error(),
                        backoff);
            }
        }
        return delivered;
    }

    /** {@code initialBackoff × 2^(attempts − 1)}, at most {@code maxBackoff}. */
    Duration backoff(int attempts) {
        Duration wait = properties.initialBackoff();
        for (int i = 1; i < attempts && wait.compareTo(properties.maxBackoff()) < 0; i++) {
            wait = wait.multipliedBy(2);
        }
        return wait.compareTo(properties.maxBackoff()) > 0 ? properties.maxBackoff() : wait;
    }

    private record Attempt(boolean ok, Integer status, String error) {}

    private Attempt send(WebhookRepository.Due d) {
        String eventId = PublicId.encode(PublicId.EVENT, d.eventId());
        String body = body(eventId, d.type(), d.object(), d.createdAt());
        long timestamp = clock.instant().getEpochSecond();
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(d.url()))
                    .timeout(properties.timeout())
                    .header("Content-Type", "application/json")
                    .header("User-Agent", "Mooring-Webhooks/1")
                    .header("Mooring-Event-Id", eventId)
                    .header("Mooring-Event-Type", d.type())
                    .header(WebhookSignature.HEADER, WebhookSignature.header(d.secret(), timestamp, body))
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            HttpResponse<Void> response = http.send(request, HttpResponse.BodyHandlers.discarding());
            int status = response.statusCode();
            return new Attempt(status >= 200 && status < 300, status, status >= 300 ? "HTTP " + status : null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Attempt(false, null, "interrupted");
        } catch (Exception e) {
            String error = e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
            return new Attempt(false, null, error.length() > 200 ? error.substring(0, 200) : error);
        }
    }

    @Component
    @ConditionalOnProperty(name = "processor.webhooks.delivery-enabled", havingValue = "true")
    static class Schedule {
        private final WebhookDeliveryWorker worker;

        Schedule(WebhookDeliveryWorker worker) {
            this.worker = worker;
        }

        @Scheduled(fixedDelayString = "${processor.webhooks.poll-interval}")
        void deliver() {
            worker.runOnce();
        }
    }
}
