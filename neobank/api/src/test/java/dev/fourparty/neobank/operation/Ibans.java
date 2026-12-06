package dev.fourparty.neobank.operation;

import java.math.BigInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Valid IBANs at "another bank", ending in chosen digits for the fake bank's magic values: 0001 is
 * returned after settling, 0002 is rejected. German IBANs ({@code DE kk bbbbbbbb aaaaaaaaaa}), because
 * their last digits are the free account number; a Portuguese IBAN ends in national check digits and can
 * never end in 01. Each call returns a new one, so tests linking the same kind don't collide.
 */
final class Ibans {

    private static final AtomicLong NEXT = new AtomicLong(System.nanoTime() % 1_000_000L);
    private static final BigInteger NINETY_SEVEN = BigInteger.valueOf(97);

    private Ibans() {}

    /** A German IBAN whose 10-digit account number ends in {@code suffix} (up to 4 digits). */
    static String endingWith(String suffix) {
        String prefix = String.format("%06d", NEXT.incrementAndGet() % 1_000_000L);
        String account = (prefix + "0000").substring(0, 10 - suffix.length()) + suffix;
        String bban = "37040044" + account;
        // ISO 13616: country and "00" moved to the end, D = 13, E = 14; check = 98 - (number mod 97).
        int remainder = new BigInteger(bban + "1314" + "00").mod(NINETY_SEVEN).intValue();
        return "DE" + String.format("%02d", 98 - remainder) + bban;
    }

    /** One that settles normally. */
    static String settles() {
        return endingWith("5000");
    }
}
