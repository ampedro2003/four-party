package dev.fourparty.neobank.fx;

import dev.fourparty.neobank.error.ApiException;
import dev.fourparty.neobank.error.ErrorCode;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.stereotype.Component;

/**
 * The mocked market (ADR 0040): each currency's rate against the euro drifts slowly and smoothly around
 * its configured centre, the same for everyone at the same minute, so a quote a few seconds later can
 * differ and an hour later does. Cross rates go through the euro.
 */
@Component
public class FxRates {

    /** Twelve decimal places, as {@code fx_quotes.rate} stores them. */
    static final int SCALE = 12;

    private final FxProperties properties;

    public FxRates(FxProperties properties) {
        this.properties = properties;
    }

    public Set<String> currencies() {
        return new TreeSet<>(properties.midRates().keySet());
    }

    public boolean supports(String currency) {
        return properties.midRates().containsKey(currency);
    }

    /** Units of {@code to} per unit of {@code from}, at the mid, at this moment. */
    public BigDecimal mid(String from, String to, Instant at) {
        return perEuro(to, at).divide(perEuro(from, at), MathContext.DECIMAL64).setScale(SCALE, RoundingMode.HALF_EVEN);
    }

    /** Units of the currency per euro: the centre, moved by a slow wave of up to {@code wobble}. */
    BigDecimal perEuro(String currency, Instant at) {
        BigDecimal centre = properties.midRates().get(currency);
        if (centre == null) {
            throw new ApiException(ErrorCode.CURRENCY_NOT_SUPPORTED, currency + " isn't a currency Cais holds.");
        }
        if (currency.equals("EUR")) {
            return BigDecimal.ONE;
        }
        // One cycle an hour, each currency at its own phase; whole minutes, so a minute's quotes agree.
        double minutes = Math.floorDiv(at.getEpochSecond(), 60);
        double phase = (currency.hashCode() & 0xff) / 255.0 * 2 * Math.PI;
        // StrictMath gives the same bits on every JVM, and the drift is cut to 9 decimals, so every
        // replica quotes the same mid. A mock market: the result is a decimal from here on.
        double wave = StrictMath.sin(2 * Math.PI * minutes / 60 + phase);
        BigDecimal drift = BigDecimal.valueOf(wave)
                .setScale(9, java.math.RoundingMode.HALF_EVEN)
                .multiply(properties.wobble());
        return centre.multiply(BigDecimal.ONE.add(drift), MathContext.DECIMAL64);
    }
}
