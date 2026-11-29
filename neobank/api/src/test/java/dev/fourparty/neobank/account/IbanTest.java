package dev.fourparty.neobank.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class IbanTest {

    /** The published example Portuguese IBAN (SWIFT IBAN registry): PT50 0002 0123 1234 5678 9015 4. */
    private static final String REGISTRY_EXAMPLE = "PT50000201231234567890154";

    @Test
    void reproducesThePublishedExampleIban() {
        assertThat(Iban.portuguese("0002", "0123", 12345678901L)).isEqualTo(REGISTRY_EXAMPLE);
    }

    @Test
    void everyGeneratedIbanPassesAnIndependentMod97Check() {
        for (long accountNumber = 0; accountNumber < 2_000; accountNumber++) {
            String iban = Iban.portuguese("8888", "0001", accountNumber * 49_999_999L);
            assertThat(iban).hasSize(25).startsWith("PT");
            assertThat(IndependentIbanCheck.isValid(iban)).as(iban).isTrue();
        }
    }

    @Test
    void theIndependentCheckCatchesASingleWrongDigitAndASwap() {
        // Proves the check used above isn't trivially true.
        assertThat(IndependentIbanCheck.isValid(REGISTRY_EXAMPLE)).isTrue();
        assertThat(IndependentIbanCheck.isValid("PT50000201231234567890155")).isFalse(); // last digit changed
        assertThat(IndependentIbanCheck.isValid("PT50000201231234567809154")).isFalse(); // two digits swapped
    }

    @Test
    void groupsInFoursForDisplay() {
        assertThat(Iban.grouped(REGISTRY_EXAMPLE)).isEqualTo("PT50 0002 0123 1234 5678 9015 4");
    }

    @Test
    void refusesInvalidInputs() {
        assertThatThrownBy(() -> Iban.portuguese("888", "0001", 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Iban.portuguese("8888", "00A1", 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Iban.portuguese("8888", "0001", 100_000_000_000L))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /**
     * ISO 13616 validation written differently from {@link Iban} on purpose (digit by digit, no
     * BigInteger), so a shared bug can't make both agree: move the first four characters to the end,
     * turn letters into numbers, and the remainder mod 97 must be 1.
     */
    static final class IndependentIbanCheck {
        static boolean isValid(String iban) {
            String rearranged = iban.substring(4) + iban.substring(0, 4);
            int remainder = 0;
            for (int i = 0; i < rearranged.length(); i++) {
                char c = rearranged.charAt(i);
                String digits = Character.isLetter(c) ? Integer.toString(c - 'A' + 10) : String.valueOf(c);
                for (int j = 0; j < digits.length(); j++) {
                    remainder = (remainder * 10 + (digits.charAt(j) - '0')) % 97;
                }
            }
            return remainder == 1;
        }
    }
}
