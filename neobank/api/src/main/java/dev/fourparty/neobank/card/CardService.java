package dev.fourparty.neobank.card;

import dev.fourparty.neobank.account.Account;
import dev.fourparty.neobank.account.AccountService;
import dev.fourparty.neobank.account.AccountStatus;
import dev.fourparty.neobank.error.ApiException;
import dev.fourparty.neobank.error.ErrorCode;
import dev.fourparty.neobank.user.UserClosed;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Issuing virtual cards and the rules on them: status, limits, blocked categories (N3 design). */
@Service
public class CardService {

    private static final Logger log = LoggerFactory.getLogger(CardService.class);

    static final int MAX_OPEN = 3;
    static final long DEFAULT_PER_PAYMENT = 100_000; // €1,000
    static final long DEFAULT_DAILY = 200_000; // €2,000
    static final long MAX_PER_PAYMENT = 500_000; // €5,000, the bank's maximum
    static final long MAX_DAILY = 1_000_000; // €10,000
    static final int VALID_YEARS = 3;

    private final CardRepository cards;
    private final CardSecrets secrets;
    private final CardProperties properties;
    private final AccountService accounts;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    public CardService(
            CardRepository cards,
            CardSecrets secrets,
            CardProperties properties,
            AccountService accounts,
            Clock clock) {
        this.cards = cards;
        this.secrets = secrets;
        this.properties = properties;
        this.accounts = accounts;
        this.clock = clock;
    }

    /**
     * Issues a card on the user's main account, inside the idempotency transaction (MANDATORY). The user
     * row is locked first so the limit of three holds; the number is drawn until its lookup hash is free.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Card issue(UUID userId, String rawName) {
        String name = name(rawName);
        String status = cards.lockUser(userId).orElseThrow();
        if (!status.equals("ACTIVE")) {
            throw new ApiException(ErrorCode.USER_NOT_ACTIVE, "Only verified, active users can get a card.");
        }
        if (cards.countOpen(userId) >= MAX_OPEN) {
            throw new ApiException(ErrorCode.TOO_MANY_CARDS, "At most " + MAX_OPEN + " cards at a time.");
        }
        Account account = accounts.list(userId).stream()
                // The main account: card payments are in its currency, never in a currency account (N7).
                .filter(a -> a.status() == AccountStatus.ACTIVE && a.currency().equals(accounts.mainCurrency()))
                .findFirst()
                .orElseThrow(
                        () -> new ApiException(ErrorCode.ACCOUNT_NOT_ACTIVE, "No active account to link a card to."));

        Instant now = clock.instant();
        YearMonth expiry = YearMonth.from(now.atZone(ZoneOffset.UTC)).plusYears(VALID_YEARS);
        for (int attempt = 0; attempt < 5; attempt++) {
            UUID id = UUID.randomUUID();
            String pan = newPan();
            boolean inserted = cards.insert(
                    id,
                    userId,
                    account.id(),
                    secrets.encrypt(pan, id),
                    secrets.hash(pan),
                    pan.substring(pan.length() - 4),
                    expiry.getMonthValue(),
                    expiry.getYear(),
                    name,
                    DEFAULT_PER_PAYMENT,
                    DEFAULT_DAILY,
                    now);
            if (inserted) {
                return cards.findOwned(userId, id).orElseThrow();
            }
        }
        throw new IllegalStateException("Couldn't draw a free card number in 5 attempts");
    }

    @Transactional(readOnly = true)
    public List<Card> list(UUID userId) {
        return cards.findOpen(userId);
    }

    @Transactional(readOnly = true)
    public Card get(UUID userId, UUID cardId) {
        return cards.findOwned(userId, cardId).orElseThrow(CardService::notFound);
    }

    /** Final. Cancelling a cancelled card returns it unchanged (naturally idempotent). */
    @Transactional
    public Card cancel(UUID userId, UUID cardId) {
        get(userId, cardId);
        cards.cancel(userId, cardId, clock.instant());
        return get(userId, cardId);
    }

    /**
     * Sets status (ACTIVE ⇄ FROZEN), name, limits and blocked categories to the given values; null fields
     * keep theirs. One transaction with the row locked: everything is checked before anything is written,
     * so a request either applies whole or not at all, and two PATCHes can't undo each other's fields.
     */
    @Transactional
    public Card update(
            UUID userId,
            UUID cardId,
            String status,
            String rawName,
            Long perPayment,
            Long daily,
            List<MerchantCategory> blocked) {
        Card card = cards.lockOwned(userId, cardId).orElseThrow(CardService::notFound);
        if (card.status().equals("CANCELLED")) {
            throw cancelled(card);
        }
        String newStatus = status == null ? card.status() : status;
        String name = rawName == null ? card.name() : name(rawName);
        long newPerPayment = perPayment == null ? card.perPaymentLimitMinor() : perPayment;
        long newDaily = daily == null ? card.dailyLimitMinor() : daily;
        if (newPerPayment < 1 || newPerPayment > MAX_PER_PAYMENT || newDaily < 1 || newDaily > MAX_DAILY) {
            throw new ApiException(
                    ErrorCode.LIMIT_OUT_OF_RANGE,
                    "Limits go up to 500000 minor units per payment and 1000000 per day.");
        }
        if (newPerPayment > newDaily) {
            throw new ApiException(
                    ErrorCode.LIMIT_OUT_OF_RANGE, "The per-payment limit can't be above the daily limit.");
        }
        List<MerchantCategory> categories = blocked == null
                ? card.blockedCategories()
                : List.copyOf(new LinkedHashSet<>(blocked)).stream().sorted().toList();
        Instant now = clock.instant();
        if (cards.setStatus(userId, cardId, newStatus, now) == 0
                || cards.updateSettings(userId, cardId, name, newPerPayment, newDaily, categories, now) == 0) {
            throw cancelled(card);
        }
        return get(userId, cardId);
    }

    /** Number, expiry and security code, decrypted for this one response. Logged without the number. */
    @Transactional(readOnly = true)
    public Revealed reveal(UUID userId, UUID cardId) {
        Card card = get(userId, cardId);
        byte[] stored = cards.panCiphertext(userId, cardId).orElseThrow(() -> cancelled(card));
        String pan = secrets.decrypt(stored, cardId);
        log.info("Card details revealed: user {}, card {}", userId, cardId);
        return new Revealed(pan, card.expMonth(), card.expYear(), secrets.cvv(pan, card.expMonth(), card.expYear()));
    }

    public record Revealed(String number, int expMonth, int expYear, String cvv) {
        @Override
        public String toString() {
            return "Revealed[<hidden>]";
        }
    }

    /** When a user closes, their cards end with them, in the same transaction. */
    @EventListener
    public void onUserClosed(UserClosed event) {
        cards.cancelAll(event.userId(), event.at());
    }

    /** BIN, nine random digits, then the Luhn check digit: 16 digits. */
    String newPan() {
        StringBuilder digits = new StringBuilder(properties.bin());
        while (digits.length() < 15) {
            digits.append(random.nextInt(10));
        }
        return digits.append(luhnDigit(digits)).toString();
    }

    /** The digit that makes the whole number pass the Luhn check. */
    static int luhnDigit(CharSequence partial) {
        int sum = 0;
        boolean doubleIt = true; // the check digit will be at the right, so the last partial digit doubles
        for (int i = partial.length() - 1; i >= 0; i--) {
            int digit = partial.charAt(i) - '0';
            if (doubleIt) {
                digit *= 2;
                if (digit > 9) {
                    digit -= 9;
                }
            }
            sum += digit;
            doubleIt = !doubleIt;
        }
        return (10 - sum % 10) % 10;
    }

    private static String name(String raw) {
        String name = raw == null ? "" : raw.strip();
        if (name.isEmpty() || name.codePointCount(0, name.length()) > 30) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "name must be 1 to 30 characters.");
        }
        return name;
    }

    private static ApiException notFound() {
        return new ApiException(ErrorCode.NOT_FOUND, "No such card.");
    }

    private static ApiException cancelled(Card card) {
        return new ApiException(ErrorCode.CARD_CANCELLED, "Card " + card.last4() + " is cancelled.");
    }
}
