package dev.fourparty.processor.webhook;

import dev.fourparty.processor.error.ApiException;
import dev.fourparty.processor.error.ErrorCode;
import dev.fourparty.processor.error.Problem;
import java.net.URI;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** A merchant's webhook endpoints and its event log (ADR 0034). */
@Service
public class WebhookService {

    /** Enough for a few environments; more is a sign of a leak (like API keys, PR1 design). */
    static final int MAX_ENDPOINTS = 5;

    private static final SecureRandom RANDOM = new SecureRandom();

    private final WebhookRepository webhooks;
    private final WebhookDeliveryWorker worker;
    private final TransactionTemplate transactions;
    private final Clock clock;

    WebhookService(
            WebhookRepository webhooks,
            WebhookDeliveryWorker worker,
            PlatformTransactionManager transactionManager,
            Clock clock) {
        this.webhooks = webhooks;
        this.worker = worker;
        this.transactions = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    /** An endpoint; {@code secret} only where the API shows it (on creation and its replay). */
    public record Endpoint(UUID id, String url, String status, Instant createdAt, String secret) {}

    public record Created(Endpoint endpoint, boolean replayed) {}

    public Created create(UUID merchantId, String idempotencyKey, String url) {
        checkUrl(url);
        return transactions.execute(status -> {
            webhooks.lockKey(merchantId, idempotencyKey);
            Optional<WebhookRepository.Endpoint> earlier = webhooks.endpointByKey(merchantId, idempotencyKey);
            if (earlier.isPresent()) {
                if (!earlier.get().url().equals(url)) {
                    throw new ApiException(
                            ErrorCode.IDEMPOTENCY_KEY_REUSED,
                            "This Idempotency-Key was already used for another request.");
                }
                return new Created(view(earlier.get(), true), true);
            }
            if (webhooks.enabledCount(merchantId) >= MAX_ENDPOINTS) {
                throw new ApiException(
                        ErrorCode.TOO_MANY_WEBHOOK_ENDPOINTS,
                        "A merchant can have " + MAX_ENDPOINTS + " webhook endpoints; delete one first.");
            }
            Instant now = clock.instant();
            UUID id = webhooks.insertEndpoint(merchantId, idempotencyKey, url, newSecret(), now);
            return new Created(view(webhooks.endpoint(merchantId, id).orElseThrow(), true), false);
        });
    }

    public List<Endpoint> endpoints(UUID merchantId) {
        return webhooks.endpoints(merchantId).stream().map(e -> view(e, false)).toList();
    }

    public void delete(UUID merchantId, UUID id) {
        transactions.executeWithoutResult(status -> {
            if (!webhooks.disable(merchantId, id, clock.instant())) {
                throw new ApiException(ErrorCode.NOT_FOUND, "No such webhook endpoint.");
            }
        });
    }

    /** An event as the API shows it: exactly the body its deliveries send. */
    public record Event(UUID id, String body) {}

    public record Page(List<Event> data, UUID nextBefore) {}

    public Page events(UUID merchantId, UUID before, int limit) {
        List<WebhookRepository.Event> rows = webhooks.events(merchantId, before, limit + 1);
        List<Event> events = rows.stream().limit(limit).map(this::view).toList();
        return new Page(events, rows.size() > limit ? events.getLast().id() : null);
    }

    public Optional<Event> event(UUID merchantId, UUID id) {
        return webhooks.event(merchantId, id).map(this::view);
    }

    private Event view(WebhookRepository.Event e) {
        return new Event(
                e.id(),
                worker.body(
                        dev.fourparty.processor.web.PublicId.encode(dev.fourparty.processor.web.PublicId.EVENT, e.id()),
                        e.type(),
                        e.object(),
                        e.createdAt()));
    }

    private static Endpoint view(WebhookRepository.Endpoint e, boolean withSecret) {
        return new Endpoint(e.id(), e.url(), e.status(), e.createdAt(), withSecret ? e.secret() : null);
    }

    /** An absolute http(s) URL with a host. Development allows http and private hosts (ADR 0034). */
    private static void checkUrl(String url) {
        boolean ok;
        try {
            URI uri = new URI(url);
            ok = uri.isAbsolute()
                    && ("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()))
                    && uri.getHost() != null
                    && uri.getUserInfo() == null
                    && uri.getFragment() == null;
        } catch (java.net.URISyntaxException e) {
            ok = false;
        }
        if (!ok) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED,
                    "The URL is not valid.",
                    List.of(new Problem.FieldError("url", "must be an absolute http or https URL")));
        }
    }

    private static String newSecret() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return "whsec_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
