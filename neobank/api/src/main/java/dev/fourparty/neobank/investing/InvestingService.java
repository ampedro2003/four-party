package dev.fourparty.neobank.investing;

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
 * Buying and selling assets at mocked prices with the main account's euros (N8, ADR 0041).
 *
 * <p>Like an exchange (ADR 0040), a trade is priced first ({@link #quote}, 30 seconds) and then
 * executed once ({@link #execute}). Money moves on the ledger, between the customer and the bank's
 * {@code INVESTMENT_CUSTODY_EUR}; units move on {@code holdings}, always together with the executed
 * quote that explains them. Every rounding favours the bank.
 */
@Service
public class InvestingService {

    /** The largest amount (minor units) or quantity (units) a quote accepts: far above the limits. */
    static final long MAX_MINOR = 1_000_000_000_000_000L;

    static final BigDecimal MAX_QUANTITY = BigDecimal.valueOf(1_000_000_000L);

    private final InvestingProperties properties;
    private final AssetPrices prices;
    private final InvestingRepository repository;
    private final AccountService accounts;
    private final UserService users;
    private final LedgerService ledgerService;
    private final LedgerRepository ledger;
    private final Clock clock;

    public InvestingService(
            InvestingProperties properties,
            AssetPrices prices,
            InvestingRepository repository,
            AccountService accounts,
            UserService users,
            LedgerService ledgerService,
            LedgerRepository ledger,
            Clock clock) {
        this.properties = properties;
        this.prices = prices;
        this.repository = repository;
        this.accounts = accounts;
        this.users = users;
        this.ledgerService = ledgerService;
        this.ledger = ledger;
        this.clock = clock;
        // Prices are configured in euros, and custody is INVESTMENT_CUSTODY_EUR: refuse to start
        // rather than label euro prices with another currency.
        if (!"EUR".equals(accounts.mainCurrency())) {
            throw new IllegalStateException(
                    "Investing prices are in EUR; the main currency is " + accounts.mainCurrency());
        }
    }

    public record AssetPrice(String code, InvestingProperties.Asset asset, BigDecimal price) {}

    /** Every asset with its mid price now. */
    public List<AssetPrice> assets() {
        Instant now = clock.instant();
        return prices.codes().stream()
                .map(code -> new AssetPrice(code, prices.asset(code), prices.mid(code, now)))
                .toList();
    }

    public record Valued(String asset, BigDecimal quantity, long valueMinor, String currency) {}

    /** What the user holds, each valued at what selling it now at the mid would give, rounded down. */
    @Transactional(readOnly = true)
    public List<Valued> holdings(UUID userId) {
        Instant now = clock.instant();
        String currency = accounts.mainCurrency();
        return repository.holdings(userId).stream()
                .filter(h -> prices.codes().contains(h.asset()))
                .map(h -> new Valued(
                        h.asset(),
                        h.quantity(),
                        toMinor(h.quantity().multiply(prices.mid(h.asset(), now)), currency, RoundingMode.DOWN),
                        currency))
                .toList();
    }

    @Transactional(readOnly = true)
    public List<InvestingRepository.Quote> orders(UUID userId) {
        return repository.executed(userId, 100);
    }

    /**
     * Prices a trade: give the euros ({@code amountMinor}) or the units ({@code quantity}), not both.
     * Buying, the units are rounded down and the euros up; selling, the units up and the euros down.
     */
    @Transactional
    public InvestingRepository.Quote quote(
            UUID userId, String code, String side, Long amountMinor, BigDecimal quantity) {
        if ((amountMinor == null) == (quantity == null)) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Give the amount or the quantity, not both.");
        }
        InvestingProperties.Asset asset = prices.asset(code);
        boolean buy = side.equals("BUY");
        int decimals = asset.quantityDecimals();
        if (amountMinor != null && (amountMinor < 1 || amountMinor > MAX_MINOR)) {
            throw new ApiException(ErrorCode.AMOUNT_OUT_OF_RANGE, "That amount is out of range.");
        }
        if (quantity != null
                && (quantity.signum() <= 0
                        || quantity.compareTo(MAX_QUANTITY) > 0
                        || quantity.stripTrailingZeros().scale() > decimals)) {
            throw new ApiException(
                    ErrorCode.AMOUNT_OUT_OF_RANGE,
                    code + " trades in units of at most " + decimals + " decimals, more than 0.");
        }
        Account account = mainAccount(userId);
        String currency = account.currency();
        int minor = Currency.getInstance(currency).getDefaultFractionDigits();
        Instant now = clock.instant();
        BigDecimal mid = prices.mid(code, now);
        BigDecimal keep = BigDecimal.valueOf(asset.spreadBps(), 4);
        BigDecimal price = buy
                ? mid.multiply(BigDecimal.ONE.add(keep)).setScale(AssetPrices.SCALE, RoundingMode.UP)
                : mid.multiply(BigDecimal.ONE.subtract(keep)).setScale(AssetPrices.SCALE, RoundingMode.DOWN);

        BigDecimal units;
        if (quantity != null) {
            units = quantity.stripTrailingZeros();
        } else {
            BigDecimal euros = BigDecimal.valueOf(amountMinor).movePointLeft(minor);
            units = euros.divide(price, decimals, buy ? RoundingMode.DOWN : RoundingMode.UP)
                    .stripTrailingZeros();
        }
        long amount = toMinor(units.multiply(price), currency, buy ? RoundingMode.UP : RoundingMode.DOWN);

        boolean wholeHolding = false;
        if (!buy) {
            BigDecimal held = repository.held(userId, code);
            if (units.compareTo(held) > 0) {
                throw new ApiException(
                        ErrorCode.INSUFFICIENT_HOLDINGS, "You hold " + held.toPlainString() + " " + code + ".");
            }
            wholeHolding = units.compareTo(held) == 0;
        }
        BigDecimal euros = BigDecimal.valueOf(amount).movePointLeft(minor);
        boolean tooSmall = units.signum() == 0 || euros.compareTo(properties.minOrderEur()) < 0;
        if ((tooSmall && !wholeHolding) || units.signum() == 0 || euros.compareTo(properties.maxOrderEur()) > 0) {
            throw new ApiException(
                    ErrorCode.AMOUNT_OUT_OF_RANGE,
                    "An order is worth " + properties.minOrderEur().toPlainString() + " to "
                            + properties.maxOrderEur().toPlainString()
                            + " euros; selling a whole holding may be worth less.");
        }
        return repository.insert(new InvestingRepository.Quote(
                null,
                userId,
                account.id(),
                currency,
                code,
                side,
                units,
                price,
                mid,
                amount,
                now.plus(properties.quoteTtl()),
                null,
                null,
                now));
    }

    /**
     * Executes a quote, in the IdempotentExecutor's transaction (MANDATORY). The quote is locked, then
     * checked unexecuted and unexpired. A buy is the guarded debit of the customer's euros, then the
     * units; a sell is the guarded take of the units, then the euros. Either step failing rolls back
     * both.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public InvestingRepository.Quote execute(UUID userId, UUID quoteId) {
        if (!users.lockWhileActive(List.of(userId))) {
            throw new ApiException(ErrorCode.USER_NOT_ACTIVE, "Only an active user can trade.");
        }
        InvestingRepository.Quote q = repository
                .lock(quoteId, userId)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such quote."));
        if (q.executedAt() != null) {
            throw new ApiException(ErrorCode.QUOTE_ALREADY_USED, "This quote was already executed.");
        }
        Instant now = clock.instant();
        if (!now.isBefore(q.expiresAt())) {
            throw new ApiException(ErrorCode.QUOTE_EXPIRED, "This quote has expired; ask for a new one.");
        }
        UUID custody = ledger.findInternalAccount("INVESTMENT_CUSTODY_" + q.currency())
                .orElseThrow(() -> new IllegalStateException("No investment custody in " + q.currency()));
        String units = q.quantity().toPlainString() + " " + q.asset();
        UUID transactionId = null;
        if (q.side().equals("BUY")) {
            transactionId = ledgerService.post(
                    TransactionType.INVESTMENT_BUY,
                    "Bought " + units,
                    List.of(
                            Posting.voluntaryDebit(q.accountId(), q.amountMinor(), q.currency()),
                            Posting.forcedCredit(custody, q.amountMinor(), q.currency())));
            repository.add(userId, q.asset(), q.quantity(), now);
        } else {
            // A sale for nothing never touches the ledger, so its account's status is checked here.
            if (accounts.get(userId, q.accountId()).status() != AccountStatus.ACTIVE) {
                throw new ApiException(ErrorCode.ACCOUNT_NOT_ACTIVE, "Your main account isn't open.");
            }
            if (!repository.take(userId, q.asset(), q.quantity(), now)) {
                throw new ApiException(ErrorCode.INSUFFICIENT_HOLDINGS, "You no longer hold " + units + ".");
            }
            if (belowMinimum(q.amountMinor(), q.currency())
                    && repository.held(userId, q.asset()).signum() != 0) {
                // Under the minimum is allowed only for the whole holding; it grew since the quote.
                throw new ApiException(ErrorCode.QUOTE_EXPIRED, "Your holding changed; ask for a new quote.");
            }
            if (q.amountMinor() > 0) {
                transactionId = ledgerService.post(
                        TransactionType.INVESTMENT_SELL,
                        "Sold " + units,
                        List.of(
                                Posting.forcedDebit(custody, q.amountMinor(), q.currency()),
                                Posting.credit(q.accountId(), q.amountMinor(), q.currency())));
            }
        }
        if (!repository.execute(q.id(), transactionId, now)) {
            throw new IllegalStateException("Quote " + q.id() + " executed while locked");
        }
        return repository.find(q.id()).orElseThrow();
    }

    private boolean belowMinimum(long amountMinor, String currency) {
        BigDecimal euros = BigDecimal.valueOf(amountMinor)
                .movePointLeft(Currency.getInstance(currency).getDefaultFractionDigits());
        return euros.compareTo(properties.minOrderEur()) < 0;
    }

    private Account mainAccount(UUID userId) {
        return accounts.list(userId).stream()
                .filter(a -> a.currency().equals(accounts.mainCurrency()) && a.status() == AccountStatus.ACTIVE)
                .findFirst()
                .orElseThrow(() -> new ApiException(ErrorCode.ACCOUNT_NOT_ACTIVE, "Your main account isn't open."));
    }

    private static long toMinor(BigDecimal major, String currency, RoundingMode rounding) {
        return major.movePointRight(Currency.getInstance(currency).getDefaultFractionDigits())
                .setScale(0, rounding)
                .longValueExact();
    }
}
