package dev.fourparty.neobank.fundingcard;

/** Plausibility checks on a card number, before it goes to the provider. */
final class CardNumbers {

    private CardNumbers() {}

    /** 13 to 19 digits whose Luhn checksum is right (the last digit is a check digit over the others). */
    static boolean isValid(String number) {
        if (!number.matches("[0-9]{13,19}")) {
            return false;
        }
        int sum = 0;
        boolean doubleIt = false;
        for (int i = number.length() - 1; i >= 0; i--) {
            int digit = number.charAt(i) - '0';
            if (doubleIt) {
                digit *= 2;
                if (digit > 9) {
                    digit -= 9;
                }
            }
            sum += digit;
            doubleIt = !doubleIt;
        }
        return sum % 10 == 0;
    }
}
