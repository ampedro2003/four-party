package dev.fourparty.neobank.investing;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Investing in assets at mocked prices (N8, ADR 0041).
 *
 * @param assets the assets Cais trades, by code, in display order
 * @param quoteTtl how long a quote can be executed
 * @param minOrderEur the smallest order, in euros (selling a whole holding may be less)
 * @param maxOrderEur the largest order, in euros
 */
@ConfigurationProperties("neobank.investing")
public record InvestingProperties(
        Map<String, Asset> assets, Duration quoteTtl, BigDecimal minOrderEur, BigDecimal maxOrderEur) {

    /**
     * @param name what customers see
     * @param kind CRYPTO, METAL or STOCK
     * @param centre euros per unit around which the mocked price drifts
     * @param wobble how far it drifts either side, as a fraction
     * @param spreadBps what a buyer pays above the mid and a seller gets below it, in basis points
     * @param quantityDecimals the smallest fraction of a unit that can be traded (8: 0.00000001)
     */
    public record Asset(
            String name, String kind, BigDecimal centre, BigDecimal wobble, int spreadBps, int quantityDecimals) {}
}
