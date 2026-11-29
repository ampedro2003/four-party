package dev.fourparty.neobank.ledger;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;

/**
 * The position after the last entry of a history page: its {@code created_at} (microseconds, Postgres's
 * precision) and entry id. Sent to clients as an opaque base64url string (conventions §8), so they can't
 * depend on what's inside and we can change it.
 */
public record HistoryCursor(OffsetDateTime createdAt, UUID entryId) {

    /** Year 9999: anything later is forged (and Postgres couldn't compare it anyway). */
    private static final long MAX_MICROS = 253_402_300_799_999_999L;

    public static HistoryCursor after(LedgerRepository.HistoryEntry entry) {
        return new HistoryCursor(entry.createdAt().atOffset(ZoneOffset.UTC), entry.entryId());
    }

    public String encode() {
        long micros = ChronoUnit.MICROS.between(Instant.EPOCH, createdAt.toInstant());
        String plain = micros + ":" + entryId;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(plain.getBytes(StandardCharsets.UTF_8));
    }

    /** Empty if the text isn't a cursor we issued. */
    public static Optional<HistoryCursor> decode(String text) {
        try {
            String plain = new String(Base64.getUrlDecoder().decode(text), StandardCharsets.UTF_8);
            int colon = plain.indexOf(':');
            if (colon < 1) {
                return Optional.empty();
            }
            long micros = Long.parseLong(plain.substring(0, colon));
            if (micros < 0 || micros > MAX_MICROS) {
                return Optional.empty(); // not a time we could have issued
            }
            UUID entryId = UUID.fromString(plain.substring(colon + 1));
            Instant createdAt = Instant.EPOCH.plus(micros, ChronoUnit.MICROS);
            return Optional.of(new HistoryCursor(createdAt.atOffset(ZoneOffset.UTC), entryId));
        } catch (IllegalArgumentException | java.time.DateTimeException | ArithmeticException e) {
            return Optional.empty();
        }
    }
}
