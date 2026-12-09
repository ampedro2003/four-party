package dev.fourparty.neobank.investing;

import dev.fourparty.neobank.error.ApiException;
import dev.fourparty.neobank.error.ErrorCode;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * The mocked market (N8): each asset's mid price in euros drifts smoothly around its centre, once an
 * hour, by whole minutes, so every replica and every quote in a minute agree. {@code StrictMath} and a
 * 9-decimal wave keep it identical on every JVM; from there on it is decimal arithmetic only.
 */
@Component
public class AssetPrices {

    /** Prices are kept to 8 decimals of a euro. */
    public static final int SCALE = 8;

    private final InvestingProperties properties;

    public AssetPrices(InvestingProperties properties) {
        this.properties = properties;
    }

    public Set<String> codes() {
        return properties.assets().keySet();
    }

    public InvestingProperties.Asset asset(String code) {
        InvestingProperties.Asset asset = properties.assets().get(code);
        if (asset == null) {
            throw new ApiException(ErrorCode.ASSET_NOT_SUPPORTED, code + " isn't an asset Cais trades.");
        }
        return asset;
    }

    /** Euros per unit at the mid, at {@code at}. */
    public BigDecimal mid(String code, Instant at) {
        InvestingProperties.Asset asset = asset(code);
        double minutes = Math.floorDiv(at.getEpochSecond(), 60);
        double phase = (code.hashCode() & 0xff) / 255.0 * 2 * Math.PI;
        BigDecimal wave = BigDecimal.valueOf(StrictMath.sin(2 * Math.PI * minutes / 60 + phase))
                .setScale(9, RoundingMode.HALF_EVEN);
        return asset.centre()
                .multiply(BigDecimal.ONE.add(wave.multiply(asset.wobble())), MathContext.DECIMAL64)
                .setScale(SCALE, RoundingMode.HALF_EVEN);
    }
}
