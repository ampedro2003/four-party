package dev.fourparty.processor.terminal;

import dev.fourparty.processor.error.ApiException;
import dev.fourparty.processor.error.ErrorCode;
import dev.fourparty.processor.merchant.Merchant;
import dev.fourparty.processor.merchant.MerchantService;
import dev.fourparty.processor.payment.Payment;
import dev.fourparty.processor.payment.PaymentRequest;
import dev.fourparty.processor.payment.PaymentService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Hosted terminal sessions (ADR 0026): created by a merchant's server, paid from the terminal page.
 * Paying claims the session (OPEN → PAYING) in one transaction, authorizes through
 * {@link PaymentService} outside any transaction, then finishes it in another.
 */
@Service
public class TerminalService {

    static final Duration LIFETIME = Duration.ofMinutes(15);
    static final int MAX_ATTEMPTS = 5;
    /** Far longer than the network timeout (5 s): an attempt with no payment after this has died. */
    static final Duration STUCK = Duration.ofMinutes(2);

    private static final Logger log = LoggerFactory.getLogger(TerminalService.class);

    private final TerminalRepository sessions;
    private final PaymentService payments;
    private final MerchantService merchants;
    private final TerminalTokens tokens;
    private final SavedCardService savedCards;
    private final CheckoutProperties checkout;
    private final TransactionTemplate transactions;
    private final Clock clock;

    TerminalService(
            TerminalRepository sessions,
            PaymentService payments,
            MerchantService merchants,
            TerminalTokens tokens,
            SavedCardService savedCards,
            CheckoutProperties checkout,
            PlatformTransactionManager transactionManager,
            Clock clock) {
        this.savedCards = savedCards;
        this.checkout = checkout;
        this.sessions = sessions;
        this.payments = payments;
        this.merchants = merchants;
        this.tokens = tokens;
        this.transactions = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    public record Created(TerminalSession session, boolean replayed) {}

    /**
     * What the terminal page shows: the session, its merchant, its latest payment, and (online, for a
     * known customer) the customer's saved cards.
     */
    public record View(TerminalSession session, Merchant merchant, Payment payment, List<SavedCard> savedCards) {}

    // --- Merchant side.

    public Created create(
            Merchant merchant,
            String idempotencyKey,
            long amountMinor,
            String currency,
            String reference,
            String returnUrl,
            String channel,
            String customerRef) {
        String fingerprint = sha256(String.join(
                        "|",
                        String.valueOf(amountMinor),
                        currency,
                        String.valueOf(reference),
                        String.valueOf(returnUrl))
                // Only an online session adds parts, so keys stored before checkout existed still match.
                + (channel.equals("ONLINE") ? "|ONLINE|" + customerRef : ""));
        return transactions.execute(status -> {
            sessions.lockKey(merchant.id(), idempotencyKey);
            Optional<TerminalRepository.Keyed> keyed = sessions.findByKey(merchant.id(), idempotencyKey);
            if (keyed.isPresent()) {
                if (!keyed.get().fingerprint().equals(fingerprint)) {
                    throw new ApiException(
                            ErrorCode.IDEMPOTENCY_KEY_REUSED, "This Idempotency-Key was used for another session.");
                }
                return new Created(keyed.get().session(), true);
            }
            Instant now = clock.instant();
            UUID id = sessions.insert(
                    merchant.id(),
                    idempotencyKey,
                    fingerprint,
                    amountMinor,
                    currency,
                    reference,
                    returnUrl,
                    channel,
                    customerRef,
                    now,
                    now.plus(LIFETIME));
            return new Created(sessions.find(id).orElseThrow(), false);
        });
    }

    /** A merchant's own session, resolved (see {@link #resolve}). */
    public View forMerchant(Merchant merchant, UUID id) {
        View view = view(id);
        if (!view.session().merchantId().equals(merchant.id())) {
            throw notFound();
        }
        return view;
    }

    public String url(String publicId, UUID id) {
        return tokens.url(publicId, id);
    }

    // --- Terminal side: every call carries the session token.

    public View forTerminal(UUID id, String token) {
        authenticate(id, token);
        return view(id);
    }

    /** The terminal's answer to a payment attempt, and whether it is a replay of an earlier one. */
    public record Paid(View view, boolean replayed) {}

    public Paid pay(UUID id, String token, String pageKey, Method method, String challengeCode, boolean saveCard) {
        Merchant merchant = authenticate(id, token);
        // Hashed, so any key the page sends (1-255 characters) makes a payment key of fixed length.
        String attempt = sha256(pageKey);
        String paymentKey = paymentKey(id, attempt);
        TerminalSession session = sessions.find(id).orElseThrow(TerminalService::notFound);
        // An attempt that already reached the network is replayed as it was made: the saved card even
        // if deleted since, the authentication it had, and no code asked again.
        Optional<Payment> happened = payments.findByKey(merchant, paymentKey);
        PaymentRequest request = request(merchant, session, method, saveCard, happened);
        if ("CHALLENGED".equals(request.authentication()) && happened.isEmpty()) {
            authenticateCardholder(merchant, id, attempt, challengeCode);
        }
        boolean proceed = Boolean.TRUE.equals(transactions.execute(status -> claim(merchant, id, attempt, paymentKey)));
        if (!proceed) {
            // This attempt already happened. authorize replays it, or refuses another card with 422.
            Payment earlier = payments.authorize(merchant, paymentKey, request).payment();
            saveIfAsked(merchant, session, method, saveCard, earlier); // a save the network missed, again
            return new Paid(view(id), true);
        }
        Payment payment;
        try {
            payment = payments.authorize(merchant, paymentKey, request).payment();
        } catch (RuntimeException e) {
            if (payments.findByKey(merchant, paymentKey).isEmpty()) {
                // Nothing was recorded under this key, so nothing reached the network: free the session.
                transactions.executeWithoutResult(status -> sessions.abandonPaying(id, attempt, clock.instant()));
            }
            // Otherwise the session stays PAYING until its payment is final (resolveLocked).
            throw e;
        }
        finish(merchant, id, attempt, payment);
        saveIfAsked(merchant, session, method, saveCard, payment);
        return new Paid(view(id), false);
    }

    /** How the page pays: a card typed in, or (online) one of the customer's saved cards. */
    public sealed interface Method permits Card, Saved {}

    /** A saved card, by id; it pays with its network token, card-not-present, without a CVV. */
    public record Saved(UUID savedCardId) implements Method {}

    /**
     * The payment this method makes in this session, or a 400 for what the session's channel doesn't
     * take: in person, a card read by CHIP or CONTACTLESS; online, a card typed in with its security
     * code (ECOMMERCE), or one of the customer's saved cards; saving only a typed card, for a customer.
     */
    private PaymentRequest request(
            Merchant merchant, TerminalSession session, Method method, boolean saveCard, Optional<Payment> earlier) {
        String authentication = earlier.isPresent()
                ? earlier.get().authentication()
                : !session.online()
                        ? null
                        : session.amountMinor() >= checkout.challengeFromMinor() ? "CHALLENGED" : "FRICTIONLESS";
        if (saveCard && (!session.online() || session.customerRef() == null || !(method instanceof Card))) {
            throw invalid("saveCard", "needs an online session for a customer, and a card typed in");
        }
        return switch (method) {
            case Card card -> {
                if (session.online() != card.entryMode().equals("ECOMMERCE")) {
                    throw invalid(
                            "entryMode",
                            session.online() ? "must be ECOMMERCE online" : "must be CHIP or CONTACTLESS in person");
                }
                if (session.online() && card.cvv() == null) {
                    throw invalid("card.cvv", "is required online");
                }
                yield new PaymentRequest(
                        session.amountMinor(),
                        session.currency(),
                        card.number(),
                        card.expMonth(),
                        card.expYear(),
                        card.cvv(),
                        card.entryMode(),
                        session.reference(),
                        authentication,
                        saveCard);
            }
            case Saved saved -> {
                SavedCard card = session.online() && session.customerRef() != null
                        ? savedCards
                                .usable(merchant.id(), session.customerRef(), saved.savedCardId(), earlier.isPresent())
                                .orElseThrow(() -> invalid("savedCardId", "is not one of this customer's cards"))
                        : null;
                if (card == null) {
                    throw invalid("savedCardId", "saved cards are only for an online session's customer");
                }
                yield new PaymentRequest(
                        session.amountMinor(),
                        session.currency(),
                        card.token(),
                        card.expMonth(),
                        card.expYear(),
                        null,
                        "ECOMMERCE",
                        session.reference(),
                        authentication,
                        false);
            }
        };
    }

    /**
     * Mocked 3-D Secure (ADR 0042): without a code, 422 AUTHENTICATION_REQUIRED and nothing changes
     * (the page asks the cardholder and sends the same payment with it); a wrong code uses up one of
     * the session's attempts, as a decline would, so it can't be guessed.
     */
    private void authenticateCardholder(Merchant merchant, UUID id, String attempt, String challengeCode) {
        if (challengeCode == null) {
            throw new ApiException(
                    ErrorCode.AUTHENTICATION_REQUIRED, "The card issuer asks the cardholder for a code.");
        }
        if (MessageDigest.isEqual(
                challengeCode.getBytes(StandardCharsets.UTF_8),
                checkout.challengeCode().getBytes(StandardCharsets.UTF_8))) {
            return;
        }
        boolean counted = Boolean.TRUE.equals(transactions.execute(status -> {
            if (sessions.failChallenge(id, MAX_ATTEMPTS, clock.instant())) {
                return true;
            }
            refuseUnlessOpen(resolveLocked(merchant, id), attempt); // why it couldn't count: say that
            return false;
        }));
        log.info("Terminal session {}: a wrong authentication code (counted: {})", id, counted);
        throw new ApiException(ErrorCode.AUTHENTICATION_FAILED, "That code is not right.");
    }

    /**
     * Saves the card of an approved payment (captured since, too) if the attempt asked. Never fails
     * the payment: a card that couldn't be saved is logged, and the attempt's replay tries again.
     */
    private void saveIfAsked(Merchant merchant, TerminalSession session, Method method, boolean save, Payment p) {
        boolean approved = p.authorizationCode() != null && !p.status().equals("CANCELLED");
        if (!save || !(method instanceof Card card) || !approved) {
            return;
        }
        try {
            savedCards.save(merchant, session.customerRef(), p.id(), card.number(), card.expMonth(), card.expYear());
        } catch (RuntimeException e) {
            log.warn("Payment {} was approved, but its card couldn't be saved: {}", p.id(), e.toString());
        }
    }

    private static ApiException invalid(String field, String message) {
        return new ApiException(
                ErrorCode.VALIDATION_FAILED,
                "This session can't take that payment.",
                List.of(new dev.fourparty.processor.error.Problem.FieldError(field, message)));
    }

    /** The card as the terminal page took it. Never stored (a saved card keeps only a network token). */
    public record Card(String number, int expMonth, int expYear, String cvv, String entryMode) implements Method {
        @Override
        public String toString() {
            return "Card[<hidden>, " + entryMode + "]";
        }
    }

    /** Merchant keys can't start with {@code ts-} (PaymentController), so these never collide. */
    static String paymentKey(UUID id, String attempt) {
        return PaymentService.RESERVED_KEY_PREFIX + id + "-" + attempt;
    }

    /**
     * Claims the session for this attempt (true), or says the attempt already happened (false), or
     * throws what to answer instead.
     */
    private boolean claim(Merchant merchant, UUID id, String attempt, String paymentKey) {
        TerminalSession session = resolveLocked(merchant, id);
        Optional<Payment> earlier = payments.findByKey(merchant, paymentKey);
        if (earlier.isPresent() && !earlier.get().status().equals("RECEIVED")) {
            return false;
        }
        refuseUnlessOpen(session, attempt);
        sessions.startPaying(id, attempt, clock.instant());
        return true;
    }

    /** Throws what to answer when the session can't take an attempt now. */
    private void refuseUnlessOpen(TerminalSession session, String attempt) {
        boolean expired = !clock.instant().isBefore(session.expiresAt());
        switch (session.status()) {
            case "COMPLETED" -> throw new ApiException(ErrorCode.SESSION_COMPLETED, "This session has been paid.");
            case "CLOSED" ->
                throw expired && session.attempts() < MAX_ATTEMPTS
                        ? expired()
                        : new ApiException(ErrorCode.SESSION_CLOSED, "This session takes no more attempts.");
            case "PAYING" ->
                throw attempt.equals(session.payingKey())
                        ? new ApiException(
                                ErrorCode.IDEMPOTENCY_KEY_IN_PROGRESS, "This payment is still being authorized.")
                        : new ApiException(
                                ErrorCode.SESSION_BUSY, "Another payment for this session is being authorized.");
            default -> {}
        }
        if (expired) {
            throw expired();
        }
    }

    /**
     * PAYING → the attempt's outcome. If the session no longer waits for this attempt (it was given up
     * as stuck, see {@link #resolveLocked}) an authorization is cancelled, so its hold is released.
     */
    private void finish(Merchant merchant, UUID id, String attempt, Payment payment) {
        boolean authorized = payment.status().equals("AUTHORIZED");
        boolean finished = Boolean.TRUE.equals(
                transactions.execute(status -> complete(merchant, id, attempt, payment, clock.instant())));
        if (finished || !authorized) {
            return;
        }
        TerminalSession session = sessions.find(id).orElseThrow();
        if (payment.id().equals(session.paymentId())) {
            return; // a read finished it first (resolveLocked)
        }
        log.warn("Terminal session {} moved on without payment {}; cancelling it", id, payment.id());
        payments.cancel(merchant, payment.id(), PaymentService.RESERVED_KEY_PREFIX + "void-" + payment.id());
    }

    private View view(UUID id) {
        TerminalSession session = sessions.find(id).orElseThrow(TerminalService::notFound);
        Merchant merchant = merchants.findById(session.merchantId()).orElseThrow();
        boolean expiredOpen =
                session.status().equals("OPEN") && !clock.instant().isBefore(session.expiresAt());
        if (session.status().equals("PAYING") || expiredOpen) {
            session = transactions.execute(status -> {
                TerminalSession resolved = resolveLocked(merchant, id);
                if (resolved.status().equals("OPEN") && !clock.instant().isBefore(resolved.expiresAt())) {
                    sessions.closeExpired(id, clock.instant());
                    return sessions.find(id).orElseThrow();
                }
                return resolved;
            });
        }
        Payment payment = session.paymentId() == null ? null : payments.get(merchant, session.paymentId());
        List<SavedCard> cards = session.online() && session.customerRef() != null
                ? savedCards.list(merchant, session.customerRef())
                : List.of();
        return new View(session, merchant, payment, cards);
    }

    /**
     * Brings a PAYING session up to date under its row lock. Its payment, once final (the payment
     * sweeper fails one left RECEIVED), finishes it. With no payment at all after {@link #STUCK}, the
     * attempt died before reaching the network and the session is opened again; if that attempt
     * still authorizes later, {@link #finish} cancels it.
     */
    private TerminalSession resolveLocked(Merchant merchant, UUID id) {
        TerminalSession session = sessions.lock(id).orElseThrow(TerminalService::notFound);
        if (!session.status().equals("PAYING")) {
            return session;
        }
        Instant now = clock.instant();
        Optional<Payment> payment = payments.findByKey(merchant, paymentKey(id, session.payingKey()));
        if (payment.isPresent() && !payment.get().status().equals("RECEIVED")) {
            complete(merchant, id, session.payingKey(), payment.get(), now);
        } else if (payment.isEmpty() && session.updatedAt().isBefore(now.minus(STUCK))) {
            log.warn("Terminal session {} was PAYING with no payment for over {}; opening it again", id, STUCK);
            sessions.abandonPaying(id, session.payingKey(), now);
        } else {
            return session;
        }
        return sessions.find(id).orElseThrow();
    }

    /**
     * Ends the attempt with its final payment, in the caller's transaction. An approved in-person
     * (never an online) payment is captured at once, in full, as card-present terminals do (ADR 0031): the customer has
     * gone, and there is nothing left to decide. The capture key is reserved, so it can't collide.
     */
    private boolean complete(Merchant merchant, UUID id, String attempt, Payment payment, Instant now) {
        boolean authorized = payment.status().equals("AUTHORIZED");
        boolean finished = sessions.finishPaying(id, attempt, payment.id(), authorized, now);
        // Online, the merchant captures when it ships (ADR 0042), as with any API authorization.
        if (finished && authorized && !payment.entryMode().equals("ECOMMERCE")) {
            payments.autoCapture(merchant, payment.id());
        }
        return finished;
    }

    private static ApiException expired() {
        return new ApiException(ErrorCode.SESSION_EXPIRED, "This session has expired.");
    }

    private Merchant authenticate(UUID id, String token) {
        if (!tokens.matches(id, token)) {
            throw new ApiException(ErrorCode.UNAUTHORIZED, "A valid session token is required.");
        }
        TerminalSession session = sessions.find(id)
                .orElseThrow(() -> new ApiException(ErrorCode.UNAUTHORIZED, "A valid session token is required."));
        Merchant merchant = merchants.findById(session.merchantId()).orElseThrow();
        if (!merchant.active()) {
            throw new ApiException(ErrorCode.UNAUTHORIZED, "This merchant can't take payments.");
        }
        return merchant;
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static ApiException notFound() {
        return new ApiException(ErrorCode.NOT_FOUND, "No such terminal session.");
    }
}
