package dev.fourparty.neobank.authorization;

import dev.fourparty.neobank.card.CardAuthorizationView;
import dev.fourparty.neobank.card.CardLookup;
import dev.fourparty.neobank.card.MerchantCategory;
import dev.fourparty.neobank.error.ApiException;
import dev.fourparty.neobank.error.ErrorCode;
import dev.fourparty.neobank.ledger.LedgerRepository;
import dev.fourparty.neobank.ledger.LedgerService;
import dev.fourparty.neobank.ledger.Posting;
import dev.fourparty.neobank.ledger.TransactionType;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The issuer's side of card authorization (N4 design; ADRs 0019, 0020). Checks run in the documented
 * order and the first failing one decides the response code. Every message is stored with its answer,
 * so a resend gets the same answer and never a second hold.
 */
@Service
public class AuthorizationService {

    private static final Logger log = LoggerFactory.getLogger(AuthorizationService.class);
    private static final ZoneId BANK_DAY = ZoneId.of("Europe/Lisbon");
    private static final String CODE_ALPHABET = "0123456789ABCDEFGHJKLMNPQRSTUVWXYZ";

    public static final String APPROVED = "00";
    public static final String DO_NOT_HONOUR = "05";
    public static final String INVALID_CARD = "14";
    public static final String INSUFFICIENT_FUNDS = "51";
    public static final String EXPIRED_CARD = "54";
    public static final String NOT_PERMITTED = "57";
    public static final String EXCEEDS_LIMIT = "61";
    public static final String RESTRICTED_CARD = "62";
    public static final String WRONG_CVV = "82";
    public static final String DUPLICATE = "94";

    private final AuthorizationRepository authorizations;
    private final CardLookup cards;
    private final LedgerService ledger;
    private final LedgerRepository ledgerAccounts;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    public AuthorizationService(
            AuthorizationRepository authorizations,
            CardLookup cards,
            LedgerService ledger,
            LedgerRepository ledgerAccounts,
            PlatformTransactionManager transactionManager,
            Clock clock) {
        this.authorizations = authorizations;
        this.cards = cards;
        this.ledger = ledger;
        this.ledgerAccounts = ledgerAccounts;
        this.transactions = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    public record Answer(String messageId, String responseCode, String authorizationCode) {}

    public Answer authorize(AuthorizationMessage message) {
        String requestHash = requestHash(message);
        try {
            return transactions.execute(status -> decide(message, requestHash));
        } catch (ApiException e) {
            // The guarded debit refused (ADR 0019); that transaction rolled back, hold and all. Record the
            // decline in a new one.
            String code = e.code() == ErrorCode.INSUFFICIENT_FUNDS ? INSUFFICIENT_FUNDS : DO_NOT_HONOUR;
            return transactions.execute(status -> {
                authorizations.lockMessage(message.messageId());
                Optional<Answer> replay = replay(message, requestHash);
                if (replay.isPresent()) {
                    return replay.get();
                }
                Optional<CardAuthorizationView> card = cards.lockByPan(message.pan());
                return decline(message, requestHash, card.orElse(null), code);
            });
        }
    }

    private Answer decide(AuthorizationMessage message, String requestHash) {
        authorizations.lockMessage(message.messageId());
        Optional<Answer> replay = replay(message, requestHash);
        if (replay.isPresent()) {
            return replay.get();
        }
        Optional<CardAuthorizationView> found = cards.lockByPan(message.pan());
        if (authorizations.reversalExists(message.messageId())) {
            return decline(message, requestHash, found.orElse(null), DO_NOT_HONOUR);
        }
        if (found.isEmpty()) {
            return decline(message, requestHash, null, INVALID_CARD);
        }
        CardAuthorizationView view = found.get();
        String code = check(message, view);
        if (code != null) {
            return decline(message, requestHash, view, code);
        }

        UUID holds = ledgerAccounts
                .findInternalAccount("CARD_HOLDS_" + message.currency())
                .orElseThrow(() -> new IllegalStateException("No holds account for " + message.currency()));
        UUID account = view.card().accountId();
        // Throws INSUFFICIENT_FUNDS if the guarded debit refuses: handled by authorize().
        UUID hold = ledger.post(
                TransactionType.CARD_PAYMENT,
                message.merchantName(),
                java.util.List.of(
                        Posting.voluntaryDebit(account, message.amountMinor(), message.currency()),
                        Posting.credit(holds, message.amountMinor(), message.currency())));
        String authorizationCode = authorizationCode();
        authorizations.insert(row(message, requestHash, view, APPROVED, authorizationCode, hold));
        log.info(
                "Authorization {} approved: card {}, {} {}",
                message.messageId(),
                view.id(),
                message.amountMinor(),
                message.currency());
        return new Answer(message.messageId(), APPROVED, authorizationCode);
    }

    /** Checks 4–10 of the N4 design, in order: the first failing one's code, or null if all pass. */
    private String check(AuthorizationMessage message, CardAuthorizationView view) {
        var card = view.card();
        if (card.expMonth() != message.expMonth() || card.expYear() != message.expYear()) {
            return INVALID_CARD;
        }
        if (YearMonth.now(clock.withZone(BANK_DAY)).isAfter(YearMonth.of(card.expYear(), card.expMonth()))) {
            return EXPIRED_CARD;
        }
        // Card-not-present needs the CVV, unless the network vouches for the acquirer's network token
        // (ADR 0042): the acquirer kept a token, never the card or its code.
        if (message.cvv() == null
                ? message.cardNotPresent() && !message.tokenized()
                : !cards.cvvMatches(message.pan(), card.expMonth(), card.expYear(), message.cvv())) {
            return WRONG_CVV;
        }
        if (card.status().equals("CANCELLED")
                || !view.userStatus().equals("ACTIVE")
                || !view.accountStatus().equals("ACTIVE")) {
            return DO_NOT_HONOUR;
        }
        if (card.status().equals("FROZEN")) {
            return RESTRICTED_CARD;
        }
        if (!message.currency().equals(view.accountCurrency())) {
            return NOT_PERMITTED;
        }
        MerchantCategory group = MerchantCategory.ofMcc(Integer.parseInt(message.mcc()));
        if ((group != null && card.blockedCategories().contains(group))
                || (message.cardNotPresent() && card.blockedCategories().contains(MerchantCategory.ONLINE))) {
            return NOT_PERMITTED;
        }
        if (message.amountMinor() > card.perPaymentLimitMinor()) {
            return EXCEEDS_LIMIT;
        }
        Instant startOfDay =
                LocalDate.now(clock.withZone(BANK_DAY)).atStartOfDay(BANK_DAY).toInstant();
        if (authorizations.approvedSince(card.id(), startOfDay) + message.amountMinor() > card.dailyLimitMinor()) {
            return EXCEEDS_LIMIT;
        }
        return null;
    }

    /** A message seen before: the same answer if it's the same message, 94 if the id was reused. */
    private Optional<Answer> replay(AuthorizationMessage message, String requestHash) {
        return authorizations
                .find(message.messageId())
                .map(stored -> stored.requestHash().equals(requestHash)
                        ? new Answer(stored.messageId(), stored.responseCode(), stored.authorizationCode())
                        : new Answer(message.messageId(), DUPLICATE, null));
    }

    private Answer decline(AuthorizationMessage message, String requestHash, CardAuthorizationView view, String code) {
        authorizations.insert(row(message, requestHash, view, code, null, null));
        log.info("Authorization {} declined with {}", message.messageId(), code);
        return new Answer(message.messageId(), code, null);
    }

    private AuthorizationRepository.NewAuthorization row(
            AuthorizationMessage m,
            String requestHash,
            CardAuthorizationView view,
            String code,
            String authorizationCode,
            UUID hold) {
        return new AuthorizationRepository.NewAuthorization(
                m.messageId(),
                requestHash,
                m.stan(),
                m.rrn(),
                m.acquirerId(),
                view == null ? null : view.id(),
                view == null ? null : view.card().accountId(),
                m.amountMinor(),
                m.currency(),
                m.mcc(),
                m.merchantName(),
                m.merchantCity(),
                m.merchantCountry(),
                m.entryMode(),
                code,
                authorizationCode,
                hold,
                clock.instant());
    }

    /**
     * Applies a stand-in advice (ADR 0045): the network approved {@code message} on Cais's behalf when Cais
     * didn't answer, within limits Cais set with it, so Cais holds the money now whatever it would have
     * answered, even past the balance. Nothing is held if the payment was already approved (Cais's own
     * answer was lost) or reversed (the reversal came first). The same advice always gets the same outcome.
     */
    public String applyAdvice(String adviceMessageId, AuthorizationMessage message, String authorizationCode) {
        return transactions.execute(status -> {
            authorizations.lockMessage(message.messageId());
            Optional<String> before = authorizations.adviceOutcome(adviceMessageId);
            if (before.isPresent()) {
                return before.get();
            }
            String outcome = advise(message, authorizationCode);
            authorizations.insertAdvice(adviceMessageId, message.messageId(), outcome, clock.instant());
            return outcome;
        });
    }

    private String advise(AuthorizationMessage message, String authorizationCode) {
        if (authorizations.reversalExists(message.messageId())) {
            return "ALREADY_REVERSED";
        }
        Optional<Authorization> found = authorizations.find(message.messageId());
        if (found.isPresent() && !found.get().status().equals("DECLINED")) {
            return "ALREADY_APPROVED";
        }
        Optional<CardAuthorizationView> card = cards.lockByPan(message.pan());
        if (card.isEmpty()) {
            // The network stands in only for cards Cais approved before, so this means a broken link.
            log.error("Advice for {} names a card Cais doesn't have; nothing held", message.messageId());
            return "UNKNOWN_CARD";
        }
        CardAuthorizationView view = card.get();
        // The customer pays, even past the balance (forced): the network already told the merchant yes.
        // An account that can't take it (closed, another currency) leaves the loss with the bank.
        UUID from = view.accountStatus().equals("ACTIVE")
                        && view.accountCurrency().equals(message.currency())
                ? view.card().accountId()
                : ledgerAccounts
                        .findInternalAccount("CARD_LOSSES_" + message.currency())
                        .orElseThrow(() -> new IllegalStateException("No losses account for " + message.currency()));
        UUID holds = ledgerAccounts
                .findInternalAccount("CARD_HOLDS_" + message.currency())
                .orElseThrow(() -> new IllegalStateException("No holds account for " + message.currency()));
        UUID hold = ledger.post(
                TransactionType.CARD_PAYMENT,
                message.merchantName(),
                java.util.List.of(
                        Posting.forcedDebit(from, message.amountMinor(), message.currency()),
                        Posting.credit(holds, message.amountMinor(), message.currency())));
        if (found.isPresent()) {
            if (authorizations.approveDeclined(found.get().id(), view.id(), from, authorizationCode, hold) != 1) {
                throw new IllegalStateException("Authorization " + message.messageId() + " changed while advised");
            }
        } else {
            AuthorizationRepository.NewAuthorization row =
                    row(message, requestHash(message), view, APPROVED, authorizationCode, hold);
            authorizations.insert(withAccount(row, from));
            authorizations.markStandIn(message.messageId());
        }
        log.warn(
                "Authorization {} approved by the network on our behalf: {} {} held",
                message.messageId(),
                message.amountMinor(),
                message.currency());
        return "HELD";
    }

    private static AuthorizationRepository.NewAuthorization withAccount(
            AuthorizationRepository.NewAuthorization a, UUID accountId) {
        return new AuthorizationRepository.NewAuthorization(
                a.messageId(),
                a.requestHash(),
                a.stan(),
                a.rrn(),
                a.acquirerId(),
                a.cardId(),
                accountId,
                a.amountMinor(),
                a.currency(),
                a.mcc(),
                a.merchantName(),
                a.merchantCity(),
                a.merchantCountry(),
                a.entryMode(),
                a.responseCode(),
                a.authorizationCode(),
                a.holdTransactionId(),
                a.now());
    }

    /**
     * Cancels an authorization: releases its hold if it was approved, and in every case records the
     * reversal, so an authorization that arrives later is declined (ADR 0020). Repeats are harmless.
     */
    public Answer reverse(String messageId, String originalMessageId, String reason) {
        return transactions.execute(status -> {
            authorizations.lockMessage(originalMessageId);
            Instant now = clock.instant();
            authorizations.insertReversal(originalMessageId, messageId, reason, now);
            authorizations
                    .find(originalMessageId)
                    .filter(a -> a.status().equals("APPROVED"))
                    .ifPresent(approved -> release(approved, now));
            return new Answer(messageId, APPROVED, null);
        });
    }

    /**
     * Releases holds older than {@code maxAge} (N5): each in its own transaction, under its message lock,
     * so it can't interleave with a clearing record or a reversal for it. Returns how many expired.
     */
    public int expireHolds(java.time.Duration maxAge, int limit) {
        Instant cutoff = clock.instant().minus(maxAge);
        int expired = 0;
        for (String messageId : authorizations.approvedBefore(cutoff, limit)) {
            try {
                Boolean done = transactions.execute(status -> {
                    authorizations.lockMessage(messageId);
                    Optional<Authorization> found = authorizations
                            .find(messageId)
                            .filter(a -> a.status().equals("APPROVED")
                                    && a.createdAt().isBefore(cutoff));
                    found.ifPresent(approved -> expire(approved, clock.instant()));
                    return found.isPresent();
                });
                expired += Boolean.TRUE.equals(done) ? 1 : 0;
            } catch (RuntimeException e) {
                // One bad hold must not block the others behind it (they are taken oldest first).
                log.error("Hold {} not expired", messageId, e);
            }
        }
        return expired;
    }

    private void expire(Authorization approved, Instant now) {
        UUID release = postRelease(approved, approved.amountMinor(), "Expired: " + approved.merchantName());
        if (authorizations.markExpired(approved.id(), release, now) != 1) {
            throw new IllegalStateException("Authorization " + approved.messageId() + " changed while expiring");
        }
        log.info("Authorization {} expired; hold released", approved.messageId());
    }

    /** Gives (part of) a hold back to the cardholder: CARD_PAYMENT_REVERSAL of the hold (ADR 0019). */
    UUID postRelease(Authorization approved, long amountMinor, String description) {
        UUID holds = ledgerAccounts
                .findInternalAccount("CARD_HOLDS_" + approved.currency())
                .orElseThrow();
        return ledger.post(
                TransactionType.CARD_PAYMENT_REVERSAL,
                description,
                approved.holdTransactionId(),
                java.util.List.of(
                        Posting.forcedDebit(holds, amountMinor, approved.currency()),
                        Posting.forcedCredit(approved.accountId(), amountMinor, approved.currency())));
    }

    private void release(Authorization approved, Instant now) {
        UUID release = postRelease(approved, approved.amountMinor(), "Released: " + approved.merchantName());
        if (authorizations.markReversed(approved.id(), release, now) != 1) {
            // Can't happen under the message lock; if it does, roll back rather than release twice.
            throw new IllegalStateException("Authorization " + approved.messageId() + " changed while reversing");
        }
        log.info("Authorization {} reversed; hold released", approved.messageId());
    }

    private String authorizationCode() {
        StringBuilder code = new StringBuilder(6);
        for (int i = 0; i < 6; i++) {
            code.append(CODE_ALPHABET.charAt(random.nextInt(CODE_ALPHABET.length())));
        }
        return code.toString();
    }

    /**
     * What makes two messages "the same": everything but the transmission time and the security code,
     * with the card's lookup hash in place of its number (a plain SHA-256 of a card number could be
     * brute-forced back). The CVV is left out entirely: even hashed, three digits are trivially
     * recovered, and PCI forbids keeping it after authorization.
     */
    private String requestHash(AuthorizationMessage m) {
        String canonical = String.join(
                        "|",
                        m.messageId(),
                        m.stan(),
                        m.rrn(),
                        m.acquirerId(),
                        cards.hash(m.pan()),
                        String.valueOf(m.expMonth()),
                        String.valueOf(m.expYear()),
                        m.cvv() == null ? "no-cvv" : "cvv", // only whether one came: nothing derived from a CVV is kept
                        String.valueOf(m.amountMinor()),
                        m.currency(),
                        m.entryMode(),
                        m.merchantName(),
                        m.mcc(),
                        m.merchantCity(),
                        m.merchantCountry())
                // Only a tokenized message adds a part, so hashes stored before ADR 0042 still match.
                + (m.tokenized() ? "|tokenized" : "");
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
