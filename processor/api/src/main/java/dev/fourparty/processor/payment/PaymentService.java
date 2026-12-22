package dev.fourparty.processor.payment;

import dev.fourparty.processor.error.ApiException;
import dev.fourparty.processor.error.ErrorCode;
import dev.fourparty.processor.merchant.Merchant;
import dev.fourparty.processor.webhook.WebhookEvents;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Payments as a state machine (ADR 0025). Authorizing records the payment, calls the network outside
 * any transaction, then concludes: AUTHORIZED, DECLINED, or FAILED with a reversal queued when the
 * outcome is unknown.
 */
@Service
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    /** Network response codes in the merchant's words (PR2 design). */
    static final Map<String, String> DECLINE_REASONS = Map.of(
            "51", "INSUFFICIENT_FUNDS",
            "54", "EXPIRED_CARD",
            "14", "INVALID_CARD",
            "61", "LIMIT_EXCEEDED",
            "62", "CARD_RESTRICTED",
            "57", "NOT_PERMITTED",
            "82", "INVALID_SECURITY_CODE",
            "91", "ISSUER_UNAVAILABLE");

    static final String NETWORK_UNAVAILABLE = "NETWORK_UNAVAILABLE";
    static final String NETWORK_REJECTED = "NETWORK_REJECTED";

    private final PaymentRepository payments;
    private final NetworkClient network;
    private final Fingerprints fingerprints;
    private final PaymentEvents events;
    private final TransactionTemplate transactions;
    private final Clock clock;

    PaymentService(
            PaymentRepository payments,
            NetworkClient network,
            Fingerprints fingerprints,
            PaymentEvents events,
            PlatformTransactionManager transactionManager,
            Clock clock) {
        this.payments = payments;
        this.network = network;
        this.fingerprints = fingerprints;
        this.events = events;
        this.transactions = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    /** A result: the payment as it is now, and whether the request was a replay of an earlier one. */
    /** Keys the processor makes for itself (the hosted terminal, ADR 0026); merchants can't send them. */
    public static final String RESERVED_KEY_PREFIX = "ts-";

    public record Result(Payment payment, boolean replayed) {}

    /** The network message id of a payment: the same for every resend (ADR 0025). */
    public static String messageId(UUID paymentId) {
        return "pay-" + paymentId;
    }

    public Result authorize(Merchant merchant, String idempotencyKey, PaymentRequest request) {
        String fingerprint = fingerprints.of(canonical(request));
        Inserted inserted = transactions.execute(status -> {
            payments.lockKey(merchant.id(), idempotencyKey);
            if (payments.keyUsedByActionOrRefund(merchant.id(), idempotencyKey)) {
                throw reused();
            }
            Optional<PaymentRepository.Keyed> keyed = payments.findByKey(merchant.id(), idempotencyKey);
            if (keyed.isPresent()) {
                if (!keyed.get().fingerprint().equals(fingerprint)) {
                    throw reused();
                }
                if (keyed.get().payment().status().equals("RECEIVED")) {
                    throw new ApiException(
                            ErrorCode.IDEMPOTENCY_KEY_IN_PROGRESS, "This payment is still being authorized.");
                }
                return new Inserted(null, keyed.get().payment());
            }
            return new Inserted(
                    payments.insertReceived(merchant.id(), idempotencyKey, fingerprint, request, clock.instant()),
                    null);
        });
        if (inserted.earlier() != null) {
            return new Result(inserted.earlier(), true);
        }
        NetworkClient.Outcome outcome = call(merchant, inserted.id(), request);
        Payment concluded = transactions.execute(status -> conclude(merchant, inserted.id(), outcome));
        return new Result(concluded, false);
    }

    /** The first transaction of an authorization: the new payment's id, or the earlier payment. */
    private record Inserted(UUID id, Payment earlier) {}

    private NetworkClient.Outcome call(Merchant merchant, UUID paymentId, PaymentRequest request) {
        try {
            return network.authorize(messageId(paymentId), merchant, request);
        } catch (RuntimeException e) {
            log.error("Payment {} could not be sent to the network", paymentId, e);
            return new NetworkClient.Unknown();
        }
    }

    private Payment conclude(Merchant merchant, UUID id, NetworkClient.Outcome outcome) {
        Instant now = clock.instant();
        String event;
        if (outcome instanceof NetworkClient.Unknown) {
            if (!payments.transition(id, "RECEIVED", "FAILED", null, null, NETWORK_UNAVAILABLE, "no answer", now)) {
                return payments.find(merchant.id(), id).orElseThrow();
            }
            payments.enqueueReversal(id, "TIMEOUT", now);
            log.warn("Payment {} got no answer from the network; reversal queued", id);
            event = WebhookEvents.PAYMENT_FAILED;
        } else if (outcome instanceof NetworkClient.Rejected rejected) {
            // The network refused the message: nothing was authorized, so nothing to reverse.
            if (!payments.transition(
                    id,
                    "RECEIVED",
                    "FAILED",
                    null,
                    null,
                    NETWORK_REJECTED,
                    "network refused " + rejected.status(),
                    now)) {
                return payments.find(merchant.id(), id).orElseThrow();
            }
            event = WebhookEvents.PAYMENT_FAILED;
        } else if (outcome instanceof NetworkClient.Answered answer
                && answer.responseCode().equals("00")) {
            if (!payments.transition(
                    id, "RECEIVED", "AUTHORIZED", "00", answer.authorizationCode(), null, "approved", now)) {
                return payments.find(merchant.id(), id).orElseThrow();
            }
            event = WebhookEvents.PAYMENT_AUTHORIZED;
        } else {
            String code = ((NetworkClient.Answered) outcome).responseCode();
            if (!payments.transition(
                    id,
                    "RECEIVED",
                    "DECLINED",
                    code,
                    null,
                    DECLINE_REASONS.getOrDefault(code, "DO_NOT_HONOUR"),
                    "declined " + code,
                    now)) {
                return payments.find(merchant.id(), id).orElseThrow();
            }
            event = WebhookEvents.PAYMENT_DECLINED;
        }
        // One read serves both the webhook event and the answer.
        Payment concluded = payments.find(merchant.id(), id).orElseThrow();
        events.emit(concluded, event, now);
        return concluded;
    }

    /** The payment made with this Idempotency-Key, if any. */
    public Optional<Payment> findByKey(Merchant merchant, String idempotencyKey) {
        return payments.findByKey(merchant.id(), idempotencyKey).map(PaymentRepository.Keyed::payment);
    }

    public Payment get(Merchant merchant, UUID id) {
        return payments.find(merchant.id(), id).orElseThrow(PaymentService::notFound);
    }

    public List<Payment> latest(Merchant merchant) {
        return payments.latest(merchant.id(), 50);
    }

    /**
     * {@code AUTHORIZED → CAPTURED}, for the whole amount or ({@code amountMinor}) part of it. The
     * captured amount is what clearing presents; money moves with settlement (ADR 0031).
     */
    public Result capture(Merchant merchant, UUID id, String idempotencyKey, Long amountMinor, String currency) {
        return act(merchant, id, idempotencyKey, "CAPTURE", amountMinor, currency, (payment, now) -> {
            if (currency != null && !currency.equals(payment.currency())) {
                throw new ApiException(
                        ErrorCode.VALIDATION_FAILED,
                        "A payment is captured in its own currency.",
                        List.of(new dev.fourparty.processor.error.Problem.FieldError(
                                "amount.currency", "is not the payment's currency")));
            }
            long amount = amountMinor == null ? payment.amountMinor() : amountMinor;
            if (amount > payment.amountMinor()) {
                throw new ApiException(
                        ErrorCode.CAPTURE_EXCEEDS_AUTHORIZATION,
                        "A payment can't be captured for more than was authorized.");
            }
            return payments.capture(id, amount, now);
        });
    }

    /**
     * Captures an approved terminal payment in full, in the caller's transaction (ADR 0031). Never
     * throws for a payment that is no longer AUTHORIZED (a merchant cancelled it first): it leaves it
     * as it is, so finishing the terminal session can't be rolled back by it.
     */
    public void autoCapture(Merchant merchant, UUID id) {
        transactions.executeWithoutResult(status -> {
            String key = RESERVED_KEY_PREFIX + "capture-" + id;
            payments.lockKey(merchant.id(), key);
            if (payments.findAction(merchant.id(), key).isPresent()) {
                return;
            }
            Optional<Payment> payment = payments.lock(merchant.id(), id);
            Instant now = clock.instant();
            if (payment.isEmpty()
                    || !payment.get().status().equals("AUTHORIZED")
                    || !payments.capture(id, payment.get().amountMinor(), now)) {
                log.warn("Terminal payment {} not captured: no longer AUTHORIZED", id);
                return;
            }
            payments.insertAction(merchant.id(), key, id, "CAPTURE", null, null, now);
            events.emit(merchant.id(), id, WebhookEvents.PAYMENT_CAPTURED, now);
        });
    }

    /** {@code AUTHORIZED → CANCELLED}, with a reversal queued to release the hold. */
    public Result cancel(Merchant merchant, UUID id, String idempotencyKey) {
        return act(merchant, id, idempotencyKey, "CANCEL", null, null, (payment, now) -> {
            if (!payments.transition(id, "AUTHORIZED", "CANCELLED", null, null, null, "cancel", now)) {
                return false;
            }
            payments.enqueueReversal(id, "CANCELLED", now);
            return true;
        });
    }

    /** A guarded state change; false if the payment was not AUTHORIZED. */
    private interface Move {
        boolean apply(Payment payment, Instant now);
    }

    private Result act(
            Merchant merchant,
            UUID id,
            String idempotencyKey,
            String action,
            Long amountMinor,
            String currency,
            Move move) {
        return transactions.execute(status -> {
            payments.lockKey(merchant.id(), idempotencyKey);
            // Payment operations and refunds share one key space per merchant (payments.yaml).
            if (payments.keyUsedByPaymentOrRefund(merchant.id(), idempotencyKey)) {
                throw reused();
            }
            Optional<PaymentRepository.Action> done = payments.findAction(merchant.id(), idempotencyKey);
            if (done.isPresent()) {
                if (!done.get().paymentId().equals(id)
                        || !done.get().action().equals(action)
                        || !java.util.Objects.equals(done.get().amountMinor(), amountMinor)
                        || !java.util.Objects.equals(done.get().currency(), currency)) {
                    throw reused();
                }
                return new Result(payments.find(merchant.id(), id).orElseThrow(), true);
            }
            Payment payment = payments.lock(merchant.id(), id).orElseThrow(PaymentService::notFound);
            Instant now = clock.instant();
            if (!payment.status().equals("AUTHORIZED") || !move.apply(payment, now)) {
                throw new ApiException(
                        ErrorCode.INVALID_TRANSITION,
                        "A " + payment.status() + " payment can't be "
                                + (action.equals("CAPTURE") ? "captured" : "cancelled") + ".");
            }
            payments.insertAction(merchant.id(), idempotencyKey, id, action, amountMinor, currency, now);
            // One read serves both the webhook event and the answer.
            Payment moved = payments.find(merchant.id(), id).orElseThrow();
            events.emit(
                    moved,
                    action.equals("CAPTURE") ? WebhookEvents.PAYMENT_CAPTURED : WebhookEvents.PAYMENT_CANCELLED,
                    now);
            return new Result(moved, false);
        });
    }

    /**
     * Fails RECEIVED payments nobody concluded (the processor stopped mid-call) and queues their
     * reversals, so no hold stays at the issuer (ADR 0025).
     */
    public int sweepStaleReceived(Duration olderThan, int limit) {
        return transactions.execute(status -> {
            Instant now = clock.instant();
            List<UUID> stale = payments.lockStaleReceived(now.minus(olderThan), limit);
            for (UUID id : stale) {
                if (payments.transition(
                        id, "RECEIVED", "FAILED", null, null, NETWORK_UNAVAILABLE, "never concluded", now)) {
                    payments.enqueueReversal(id, "TIMEOUT", now);
                    log.warn("Payment {} was never concluded; failed and reversal queued", id);
                }
            }
            return stale.size();
        });
    }

    /**
     * Everything a merchant sends, for the idempotency fingerprint (keyed: it contains the card number).
     * The security code counts by presence only: nothing derived from it outlives the authorization.
     */
    private static String canonical(PaymentRequest r) {
        return String.join(
                        "|",
                        String.valueOf(r.amountMinor()),
                        r.currency(),
                        r.cardNumber(),
                        String.valueOf(r.expMonth()),
                        String.valueOf(r.expYear()),
                        r.cvv() == null ? "no-cvv" : "cvv",
                        r.entryMode(),
                        r.reference() == null ? "" : r.reference())
                // Only an authenticated checkout payment adds a part, so keys stored before it still match.
                + (r.authentication() == null ? "" : "|" + r.authentication())
                + (r.saveCard() ? "|save" : "");
    }

    private static ApiException reused() {
        return new ApiException(
                ErrorCode.IDEMPOTENCY_KEY_REUSED, "This Idempotency-Key was already used for another request.");
    }

    private static ApiException notFound() {
        return new ApiException(ErrorCode.NOT_FOUND, "No such payment.");
    }
}
