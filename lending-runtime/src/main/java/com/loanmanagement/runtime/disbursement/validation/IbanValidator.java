package com.loanmanagement.runtime.disbursement.validation;

import java.math.BigInteger;
import java.util.regex.Pattern;

/**
 * Strict ISO 13616 / MOD-97-10 IBAN validator rejecting whitespace smuggling,
 * lowercase characters, malformed country-specific UAE BBANs, and invalid checksums.
 */
public final class IbanValidator {

    private static final Pattern STRICT_IBAN_PATTERN = Pattern.compile("^[A-Z]{2}[0-9]{2}[A-Z0-9]{11,30}$");
    private static final Pattern UAE_BBAN_PATTERN = Pattern.compile("^[0-9]{19}$");
    private static final BigInteger NINETY_SEVEN = BigInteger.valueOf(97);

    private IbanValidator() {
    }

    public static boolean isValidIban(String rawIban) {
        if (rawIban == null || rawIban.length() < 15 || rawIban.length() > 34) {
            return false;
        }
        if (!STRICT_IBAN_PATTERN.matcher(rawIban).matches()) {
            return false;
        }
        if (rawIban.startsWith("AE")) {
            if (rawIban.length() != 23 || !UAE_BBAN_PATTERN.matcher(rawIban.substring(4)).matches()) {
                return false;
            }
        }
        String rearranged = rawIban.substring(4) + rawIban.substring(0, 4);
        StringBuilder numeric = new StringBuilder(rearranged.length() * 2);
        for (int i = 0; i < rearranged.length(); i++) {
            char ch = rearranged.charAt(i);
            if (ch >= 'A' && ch <= 'Z') {
                numeric.append(ch - 'A' + 10);
            } else {
                numeric.append(ch);
            }
        }
        return new BigInteger(numeric.toString()).mod(NINETY_SEVEN).intValue() == 1;
    }
}
