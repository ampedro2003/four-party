package dev.fourparty.neobank.account;

import java.math.BigInteger;

/**
 * Mocked Portuguese IBANs (design doc, "Mocked IBAN"):
 *
 * <pre>
 * PT 50 0002 0123 12345678901 54
 * │  │  │    │    │           └ national check digits (2)
 * │  │  │    │    └ account number (11)
 * │  │  │    └ branch code (4)
 * │  │  └ bank code (4)
 * │  └ IBAN check digits (2)
 * └ country
 * </pre>
 *
 * Both check-digit pairs use the same ISO 7064 MOD 97-10 idea: pick the two digits that make a number
 * leave remainder 1 when divided by 97, so a single wrong or swapped digit is always caught.
 */
public final class Iban {

    private static final BigInteger NINETY_SEVEN = BigInteger.valueOf(97);

    private Iban() {}

    /** Builds a valid IBAN. Inputs must be all digits of the right length. */
    public static String portuguese(String bankCode, String branchCode, long accountNumber) {
        requireDigits(bankCode, 4, "bank code");
        requireDigits(branchCode, 4, "branch code");
        if (accountNumber < 0 || accountNumber > 99_999_999_999L) {
            throw new IllegalArgumentException("account number must fit in 11 digits");
        }
        String nineteen = bankCode + branchCode + String.format("%011d", accountNumber);
        String bban = nineteen + nationalCheckDigits(nineteen);
        return "PT" + ibanCheckDigits("PT", bban) + bban;
    }

    /**
     * Portuguese NIB check digits: {@code 98 - (number × 100 mod 97)}. Appending them makes the 21-digit
     * number leave remainder 1 mod 97.
     */
    static String nationalCheckDigits(String nineteenDigits) {
        int remainder = new BigInteger(nineteenDigits + "00").mod(NINETY_SEVEN).intValue();
        return String.format("%02d", 98 - remainder);
    }

    /**
     * ISO 13616 check digits: move the country code and "00" to the end, turn letters into numbers
     * (A = 10 … Z = 35), then {@code 98 - (number mod 97)}.
     */
    static String ibanCheckDigits(String countryCode, String bban) {
        String rearranged = bban + lettersToDigits(countryCode) + "00";
        int remainder = new BigInteger(rearranged).mod(NINETY_SEVEN).intValue();
        return String.format("%02d", 98 - remainder);
    }

    /**
     * True for a well-formed IBAN of any country (ISO 13616): two letters, two check digits, then 11 to
     * 30 letters or digits, and the whole leaves remainder 1 mod 97 once rearranged. Expects the compact
     * form (no spaces), upper case; see {@link #normalize}. Country-specific lengths are not checked.
     */
    public static boolean isValid(String iban) {
        if (iban == null || !iban.matches("[A-Z]{2}[0-9]{2}[A-Z0-9]{11,30}")) {
            return false;
        }
        String rearranged = iban.substring(4) + iban.substring(0, 4);
        StringBuilder digits = new StringBuilder();
        for (char c : rearranged.toCharArray()) {
            digits.append(Character.isLetter(c) ? String.valueOf(c - 'A' + 10) : String.valueOf(c));
        }
        return new BigInteger(digits.toString()).mod(NINETY_SEVEN).intValue() == 1;
    }

    /** What people type, as stored: spaces removed, upper case. {@code "pt50 0002 …"} → {@code "PT500002…"}. */
    public static String normalize(String iban) {
        return iban == null ? null : iban.replaceAll("\\s", "").toUpperCase(java.util.Locale.ROOT);
    }

    /** For display: {@code PT50 0002 0123 1234 5678 9015 4}. The API and database store it ungrouped. */
    public static String grouped(String iban) {
        return iban.replaceAll("(.{4})(?!$)", "$1 ");
    }

    private static String lettersToDigits(String letters) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < letters.length(); i++) {
            out.append(letters.charAt(i) - 'A' + 10);
        }
        return out.toString();
    }

    private static void requireDigits(String value, int length, String name) {
        if (value == null || !value.matches("[0-9]{" + length + "}")) {
            throw new IllegalArgumentException(name + " must be " + length + " digits");
        }
    }
}
