package dev.fourparty.neobank.fx;

import dev.fourparty.neobank.account.Account;
import dev.fourparty.neobank.account.AccountService;
import dev.fourparty.neobank.account.AccountStatus;
import dev.fourparty.neobank.error.ApiException;
import dev.fourparty.neobank.error.ErrorCode;
import dev.fourparty.neobank.ledger.LedgerRepository;
import dev.fourparty.neobank.ledger.LedgerService;
import dev.fourparty.neobank.ledger.Posting;
import dev.fourparty.neobank.ledger.TransactionType;
import dev.fourparty.neobank.user.UserService;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.util.Currency;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Exchanges between one user's accounts (N7, ADR 0040). A quote fixes both amounts for a short time;
 * exchanging it is one ledger transaction: {@code customer(sell) −s, FX_POSITION(sell) +s,
 * FX_POSITION(buy) −b, customer(buy) +b}, zero in each currency. Every rounding goes to the bank: what
 * the customer gets is rounded down, what they pay is rounded up, so the customer's rate is never better
 * than the one quoted.
 */
@Service
public class FxService {

    private final FxProperties properties;
    private final FxRates rates;
    private final FxRepository quotes;
    private final AccountService accounts;
    private final UserService users;
    private final LedgerService ledgerService;
    private final LedgerRepository ledger;
    private final Clock clock;

    public FxService(
            FxProperties properties,
            FxRates rates,
            FxRepository quotes,
            AccountService accounts,
            UserService users,
            LedgerService ledgerService,
            LedgerRepository ledger,
            Clock clock) {
        this.properties = properties;
        this.rates = rates;
        this.quotes = quotes;
        this.accounts = accounts;
        this.users = users;
        this.ledgerService = ledgerService;
        this.ledger = ledger;
        this.clock = clock;
    }

    /** The largest amount a quote accepts, in minor units: far above the cap, far below overflow. */
    static final long MAX_MINOR = 1_000_000_000_000_000L;

    public record Rate(String currency, BigDecimal perEuro) {}

    /** What one euro buys of each currency now, at the mid (for display; quotes add the spread). */
    public List<Rate> rates() {
        Instant now = clock.instant();
        return rates.currencies().stream()
                .map(c -> new Rate(c, rates.mid("EUR", c, now)))
                .toList();
    }

    /**
     * Prices an exchange from one of the user's accounts to another: give exactly one of the amount to
     * sell or the amount to buy. Nothing moves until the quote is exchanged, before it expires.
     */
    @Transactional
    public FxRepository.Quote quote(UUID userId, UUID fromAccountId, UUID toAccountId, Long sellMinor, Long buyMinor) {
        if ((sellMinor == null) == (buyMinor == null)) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED, "Give the amount to sell or the amount to buy, not both.");
        }
        Account from = accounts.get(userId, fromAccountId);
        Account to = accounts.get(userId, toAccountId);
        if (from.currency().equals(to.currency())) {
            throw new ApiException(ErrorCode.CURRENCY_MISMATCH, "Both accounts hold " + from.currency() + ".");
        }
        if (from.status() != AccountStatus.ACTIVE || to.status() != AccountStatus.ACTIVE) {
            throw new ApiException(ErrorCode.ACCOUNT_NOT_ACTIVE, "Both accounts must be open.");
        }
        long given = sellMinor != null ? sellMinor : buyMinor;
        if (given < 1 || given > MAX_MINOR) {
            // Bounded before any arithmetic, so nothing a client sends can overflow a long (500).
            throw new ApiException(ErrorCode.AMOUNT_OUT_OF_RANGE, "That amount is out of range.");
        }
        Instant now = clock.instant();
        BigDecimal mid = rates.mid(from.currency(), to.currency(), now);
        BigDecimal rate = customerRate(mid);
        long sell;
        long buy;
        if (sellMinor != null) {
            sell = sellMinor;
            buy = buyFor(sell, rate, from.currency(), to.currency());
        } else {
            buy = buyMinor;
            sell = sellFor(buy, rate, from.currency(), to.currency());
            // Rounding the sell up may buy a little more than asked; the customer gets what they pay for.
            buy = buyFor(sell, rate, from.currency(), to.currency());
        }
        // Leftovers too small to buy one unit back ("dust", say $0.01 to euros) can still leave, but only
        // all of them at once, for nothing: otherwise the account could never be emptied and closed.
        boolean dust = buy == 0 && sellMinor != null && sell == from.balanceMinor();
        if (sell < 1
                || (buy < 1 && !dust)
                || eurosAtMid(sell, from.currency(), now).compareTo(properties.maxSellEur()) > 0) {
            throw new ApiException(
                    ErrorCode.AMOUNT_OUT_OF_RANGE,
                    "An exchange is worth at most " + properties.maxSellEur().toPlainString()
                            + " euros, and must buy at least the smallest unit.");
        }
        return quotes.insert(new FxRepository.Quote(
                null,
                userId,
                from.id(),
                to.id(),
                from.currency(),
                to.currency(),
                sell,
                buy,
                rate,
                mid,
                now.plus(properties.quoteTtl()),
                null,
                now));
    }

    /**
     * Exchanges a quote, in the IdempotentExecutor's transaction (MANDATORY). The quote is locked, then
     * checked unused and unexpired; the customer's debit is the guarded UPDATE in {@link LedgerService},
     * so an exchange never overdraws, whatever else moves the balance meanwhile.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public LedgerRepository.HistoryEntry exchange(UUID userId, UUID quoteId) {
        if (!users.lockWhileActive(List.of(userId))) {
            throw new ApiException(ErrorCode.USER_NOT_ACTIVE, "Only an active user can exchange.");
        }
        FxRepository.Quote q =
                quotes.lock(quoteId, userId).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such quote."));
        if (q.transactionId() != null) {
            throw new ApiException(ErrorCode.QUOTE_ALREADY_USED, "This quote was already exchanged.");
        }
        Instant now = clock.instant();
        if (!now.isBefore(q.expiresAt())) {
            throw new ApiException(ErrorCode.QUOTE_EXPIRED, "This quote has expired; ask for a new one.");
        }
        UUID sellPosition = position(q.sellCurrency());
        List<Posting> postings = new java.util.ArrayList<>(List.of(
                Posting.voluntaryDebit(q.fromAccountId(), q.sellAmountMinor(), q.sellCurrency()),
                Posting.forcedCredit(sellPosition, q.sellAmountMinor(), q.sellCurrency())));
        if (q.buyAmountMinor() > 0) {
            UUID buyPosition = position(q.buyCurrency());
            postings.add(Posting.forcedDebit(buyPosition, q.buyAmountMinor(), q.buyCurrency()));
            postings.add(Posting.credit(q.toAccountId(), q.buyAmountMinor(), q.buyCurrency()));
        }
        UUID transactionId = ledgerService.post(
                TransactionType.FX_EXCHANGE, "Exchange " + q.sellCurrency() + " to " + q.buyCurrency(), postings);
        if (q.buyAmountMinor() == 0 && accounts.get(userId, q.fromAccountId()).balanceMinor() != 0) {
            // A dust sweep is only ever the whole balance; it grew since the quote, so price it again.
            throw new ApiException(ErrorCode.QUOTE_EXPIRED, "Your balance changed; ask for a new quote.");
        }
        if (!quotes.use(q.id(), transactionId, now)) {
            throw new IllegalStateException("Quote " + q.id() + " used while locked");
        }
        return ledger.findHistoryEntry(q.fromAccountId(), transactionId)
                .orElseThrow(() -> new IllegalStateException("Entry just written is missing"));
    }

    /** The mid less the spread, rounded down: the customer's rate is never better than it should be. */
    BigDecimal customerRate(BigDecimal mid) {
        BigDecimal keep = BigDecimal.ONE.subtract(BigDecimal.valueOf(properties.spreadBps(), 4));
        return mid.multiply(keep).setScale(FxRates.SCALE, RoundingMode.DOWN); // exact product, then down
    }

    /** What selling {@code sell} minor units buys, in minor units of {@code to}, rounded down. */
    static long buyFor(long sell, BigDecimal rate, String from, String to) {
        return BigDecimal.valueOf(sell)
                .movePointLeft(digits(from))
                .multiply(rate)
                .movePointRight(digits(to))
                .setScale(0, RoundingMode.DOWN)
                .longValueExact();
    }

    /** What buying {@code buy} minor units costs, in minor units of {@code from}, rounded up. */
    static long sellFor(long buy, BigDecimal rate, String from, String to) {
        // The exact ceiling: no intermediate rounding could land just below a whole unit.
        return BigDecimal.valueOf(buy)
                .movePointLeft(digits(to))
                .movePointRight(digits(from))
                .divide(rate, 0, RoundingMode.UP)
                .longValueExact();
    }

    private BigDecimal eurosAtMid(long minor, String currency, Instant at) {
        return BigDecimal.valueOf(minor).movePointLeft(digits(currency)).multiply(rates.mid(currency, "EUR", at));
    }

    /** ISO 4217 minor units: 2 for EUR, 0 for JPY. */
    static int digits(String currency) {
        return Currency.getInstance(currency).getDefaultFractionDigits();
    }

    private UUID position(String currency) {
        return ledger.findInternalAccount("FX_POSITION_" + currency)
                .orElseThrow(() -> new IllegalStateException("No FX position in " + currency));
    }
}
