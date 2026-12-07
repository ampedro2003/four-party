package dev.fourparty.processor.web;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/**
 * Timestamps in the API (conventions §3): RFC 3339, UTC, always exactly three fractional digits, for
 * example {@code 2026-11-29T14:03:27.512Z}. Formatted explicitly rather than left to Jackson, whose
 * default drops trailing zeros ({@code .5Z}) and keeps Postgres's microseconds.
 */
public final class ApiTime {

    private static final DateTimeFormatter FORMAT =
            DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private ApiTime() {}

    /** The API form of an instant, or {@code null} for an absent one (omitted from the JSON). */
    public static String format(Instant instant) {
        return instant == null ? null : FORMAT.format(instant);
    }
}
