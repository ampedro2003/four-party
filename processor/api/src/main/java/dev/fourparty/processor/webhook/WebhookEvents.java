package dev.fourparty.processor.webhook;

import java.time.Instant;
import java.util.UUID;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * Records what happened to a merchant's payments, refunds and payouts (ADR 0034). Call it in the same
 * transaction as the change: the event and one delivery per enabled endpoint are written with it, or
 * not at all (the outbox pattern), and {@link WebhookDeliveryWorker} sends them afterwards.
 */
@Component
public class WebhookEvents {

    /** The event types; new ones may be added in a minor version (payments.yaml). */
    public static final String PAYMENT_AUTHORIZED = "payment.authorized";

    public static final String PAYMENT_DECLINED = "payment.declined";
    public static final String PAYMENT_FAILED = "payment.failed";
    public static final String PAYMENT_CAPTURED = "payment.captured";
    public static final String PAYMENT_CANCELLED = "payment.cancelled";
    public static final String PAYMENT_SETTLED = "payment.settled";
    public static final String REFUND_CREATED = "refund.created";
    public static final String REFUND_SUCCEEDED = "refund.succeeded";
    public static final String REFUND_FAILED = "refund.failed";
    public static final String PAYOUT_PAID = "payout.paid";
    /** A payment was disputed (since 1.5.0). */
    public static final String DISPUTE_CREATED = "dispute.created";
    /** A dispute moved on (represented, in arbitration). */
    public static final String DISPUTE_UPDATED = "dispute.updated";

    public static final String DISPUTE_CLOSED = "dispute.closed";

    private final WebhookRepository webhooks;
    private final JsonMapper json;

    WebhookEvents(WebhookRepository webhooks, JsonMapper json) {
        this.webhooks = webhooks;
        this.json = json;
    }

    /** {@code object} is the resource as the merchant API shows it, at this moment. */
    public UUID record(UUID merchantId, String type, Object object, Instant now) {
        UUID event = webhooks.insertEvent(merchantId, type, json.writeValueAsString(object), now);
        webhooks.enqueueDeliveries(event, merchantId, now);
        return event;
    }
}
