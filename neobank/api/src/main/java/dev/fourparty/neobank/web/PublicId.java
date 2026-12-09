package dev.fourparty.neobank.web;

import java.math.BigInteger;
import java.util.Optional;
import java.util.UUID;

/**
 * Public IDs (conventions §2): {@code <prefix>_<26 characters>}, the characters being the 128-bit UUID
 * in Crockford base32. The database stores plain {@code uuid}; the prefix is added and stripped here, at
 * the API edge, so nothing inside the app deals with strings.
 *
 * <p>26 characters × 5 bits = 130 bits, so the first character only carries the top 3 bits of the UUID
 * and is always 0–7. Crockford's alphabet leaves out I, L, O and U to avoid misreading. Because UUIDv7
 * starts with a timestamp and the encoding keeps bit order, IDs sort by creation time as strings too.
 */
public final class PublicId {

    public static final String USER = "usr";
    public static final String ACCOUNT = "acc";
    public static final String TRANSACTION = "txn";
    public static final String OPERATION = "op";
    public static final String BANK_ACCOUNT = "bac";
    public static final String FUNDING_CARD = "card";
    public static final String ISSUED_CARD = "crd";
    public static final String DISPUTE = "dsp";
    public static final String FX_QUOTE = "fxq";
    public static final String INVESTMENT_QUOTE = "ivq";

    private static final String ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";
    private static final int LENGTH = 26;
    private static final BigInteger FIVE_BITS = BigInteger.valueOf(31);

    private PublicId() {}

    /** {@code encode("usr", uuid)} → {@code usr_01JDQ7ZK3M8X4VYB2N6T9RCWHF}. */
    public static String encode(String prefix, UUID id) {
        BigInteger value = toUnsigned(id);
        StringBuilder out =
                new StringBuilder(prefix.length() + 1 + LENGTH).append(prefix).append('_');
        for (int i = LENGTH - 1; i >= 0; i--) {
            int digit = value.shiftRight(5 * i).and(FIVE_BITS).intValue();
            out.append(ALPHABET.charAt(digit));
        }
        return out.toString();
    }

    /**
     * The UUID inside a public ID, or empty if the text is not a valid ID with this prefix. Callers turn
     * empty into a 404 (an ID that can't exist is simply not found) or a 401 (a token naming no user).
     */
    public static Optional<UUID> decode(String prefix, String publicId) {
        if (publicId == null
                || publicId.length() != prefix.length() + 1 + LENGTH
                || !publicId.startsWith(prefix + "_")) {
            return Optional.empty();
        }
        String chars = publicId.substring(prefix.length() + 1);
        if (chars.charAt(0) > '7') {
            return Optional.empty(); // would need more than 128 bits
        }
        BigInteger value = BigInteger.ZERO;
        for (int i = 0; i < LENGTH; i++) {
            int digit = ALPHABET.indexOf(chars.charAt(i));
            if (digit < 0) {
                return Optional.empty();
            }
            value = value.shiftLeft(5).or(BigInteger.valueOf(digit));
        }
        return Optional.of(fromUnsigned(value));
    }

    private static BigInteger toUnsigned(UUID id) {
        BigInteger high = new BigInteger(Long.toUnsignedString(id.getMostSignificantBits()));
        BigInteger low = new BigInteger(Long.toUnsignedString(id.getLeastSignificantBits()));
        return high.shiftLeft(64).or(low);
    }

    private static UUID fromUnsigned(BigInteger value) {
        long high = value.shiftRight(64).longValue();
        long low = value.longValue(); // the lowest 64 bits
        return new UUID(high, low);
    }
}
