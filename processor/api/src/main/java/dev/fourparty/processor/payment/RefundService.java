package dev.fourparty.processor.payment;

import dev.fourparty.processor.error.ApiException;
import dev.fourparty.processor.error.ErrorCode;
import dev.fourparty.processor.error.Problem;
import dev.fourparty.processor.merchant.Merchant;
import dev.fourparty.processor.webhook.WebhookEvents;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Refunds (ADR 0033): money given back on a captured payment. Creating one only records it; the next
 * clearing run presents it to the network once the payment's sale was accepted, and the settlement
 * report that settles it debits the merchant (ADR 0031) and marks it SUCCEEDED.
 */
@Service
public class RefundService {

    private final PaymentRepository payments;
    private final RefundRepository refunds;
    private final PaymentEvents events;
    private final TransactionTemplate transactions;
    private final Clock clock;

    RefundService(
            PaymentRepository payments,
            RefundRepository refunds,
            PaymentEvents events,
            PlatformTransactionManager transactionManager,
            Clock clock) {
        this.payments = payments;
        this.refunds = refunds;
        this.events = events;
        this.transactions = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    public record Result(Refund refund, boolean replayed) {}

    /**
     * Refunds {@code amountMinor} (or all that is left) of a CAPTURED or SETTLED payment whose clearing
     * was not rejected. The amount is reserved on the payment with one conditional UPDATE, so two
     * refunds at once can't give back more than was captured.
     */
    public Result create(
            Merchant merchant,
            UUID paymentId,
            String idempotencyKey,
            Long amountMinor,
            String currency,
            String reason) {
        String fingerprint = paymentId + "|" + amountMinor + "|" + currency + "|" + (reason == null ? "" : reason);
        return transactions.execute(status -> {
            payments.lockKey(merchant.id(), idempotencyKey);
            if (payments.findByKey(merchant.id(), idempotencyKey).isPresent()
                    || payments.findAction(merchant.id(), idempotencyKey).isPresent()) {
                throw reused();
            }
            Optional<RefundRepository.Keyed> earlier = refunds.findByKey(merchant.id(), idempotencyKey);
            if (earlier.isPresent()) {
                if (!earlier.get().fingerprint().equals(fingerprint)) {
                    throw reused();
                }
                return new Result(earlier.get().refund(), true);
            }
            Payment payment = payments.lock(merchant.id(), paymentId)
                    .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such payment."));
            boolean refundable =
                    (payment.status().equals("CAPTURED") || payment.status().equals("SETTLED"))
                            && !"REJECTED".equals(payment.clearingStatus());
            if (!refundable) {
                throw new ApiException(
                        ErrorCode.PAYMENT_NOT_REFUNDABLE,
                        "A " + payment.status() + " payment can't be refunded"
                                + (payment.status().equals("AUTHORIZED") ? "; cancel it instead." : "."));
            }
            if (currency != null && !currency.equals(payment.currency())) {
                throw new ApiException(
                        ErrorCode.VALIDATION_FAILED,
                        "A payment is refunded in its own currency.",
                        List.of(new Problem.FieldError("amount.currency", "is not the payment's currency")));
            }
            // Disputes the merchant hasn't won hold part of the payment: the network refuses refunds of it
            // (acquirer.yaml), and the cardholder would get it back twice (PR7).
            long left = payment.capturedAmountMinor() - payment.refundedAmountMinor() - payment.disputedAmountMinor();
            long amount = amountMinor == null ? left : amountMinor;
            if (left <= 0 || amount > left) {
                throw new ApiException(
                        ErrorCode.REFUND_EXCEEDS_CAPTURE,
                        "Only " + Math.max(left, 0) + " of this payment is left to refund.");
            }
            if (!payments.reserveRefund(paymentId, amount)) {
                throw new ApiException(ErrorCode.REFUND_EXCEEDS_CAPTURE, "Not that much is left to refund.");
            }
            Instant now = clock.instant();
            UUID id = refunds.insert(
                    merchant.id(), paymentId, idempotencyKey, fingerprint, amount, payment.currency(), reason, now);
            events.emitRefund(id, WebhookEvents.REFUND_CREATED, now);
            return new Result(refunds.find(id).orElseThrow(), false);
        });
    }

    public Refund get(Merchant merchant, UUID id) {
        return refunds.find(merchant.id(), id)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such refund."));
    }

    public List<Refund> ofPayment(Merchant merchant, UUID paymentId) {
        if (payments.find(merchant.id(), paymentId).isEmpty()) {
            throw new ApiException(ErrorCode.NOT_FOUND, "No such payment.");
        }
        return refunds.ofPayment(merchant.id(), paymentId);
    }

    public List<Refund> latest(Merchant merchant) {
        return refunds.latest(merchant.id(), 50);
    }

    private static ApiException reused() {
        return new ApiException(
                ErrorCode.IDEMPOTENCY_KEY_REUSED, "This Idempotency-Key was already used for another request.");
    }
}
