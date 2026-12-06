package dev.fourparty.neobank.card;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code neobank.cards.*} (N3 design; ADR 0018).
 *
 * @param bin the first six digits of every card we issue
 * @param panKey AES-256 key for card numbers, base64 (32 bytes)
 * @param panHashKey HMAC key for the card number's lookup hash, base64 (32 bytes); not the same as panKey
 * @param cvvKey HMAC key the security code is derived with, base64 (32 bytes)
 */
@ConfigurationProperties("neobank.cards")
public record CardProperties(String bin, String panKey, String panHashKey, String cvvKey) {}
