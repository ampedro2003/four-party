package dev.fourparty.processor.payment;

import dev.fourparty.processor.webhook.WebhookEvents;
import java.time.Instant;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Webhook events about payments and refunds (ADR 0034), with the resource as the merchant API shows it
 * at that moment. Call it in the transaction that made the change.
 */
@Component
public class PaymentEvents {

    private final PaymentRepository payments;
    private final RefundRepository refunds;
    private final WebhookEvents events;

    PaymentEvents(PaymentRepository payments, RefundRepository refunds, WebhookEvents events) {
        this.payments = payments;
        this.refunds = refunds;
        this.events = events;
    }

    public void emit(UUID merchantId, UUID paymentId, String type, Instant now) {
        emit(payments.find(merchantId, paymentId).orElseThrow(), type, now);
    }

    /** The event for a payment the caller has just read in its transaction: no second read. */
    public void emit(Payment payment, String type, Instant now) {
        events.record(payment.merchantId(), type, PaymentController.PaymentResponse.from(payment), now);
    }

    public void emitRefund(UUID refundId, String type, Instant now) {
        Refund refund = refunds.find(refundId).orElseThrow();
        events.record(refund.merchantId(), type, RefundController.RefundResponse.from(refund), now);
    }
}
