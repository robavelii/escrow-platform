package et.escrow.keycloak.phoneotp;

import java.util.Optional;
import java.util.regex.Pattern;

/** Ethiopian mobile numbers (Ethio Telecom 09…, Safaricom 07…), as people type them, in E.164 form: {@code +2519XXXXXXXX}. */
public final class PhoneNumbers {
    private static final Pattern MOBILE = Pattern.compile("^[79]\\d{8}$");

    private PhoneNumbers() {}

    /** The number in E.164, or empty when it is not an Ethiopian mobile number. Spaces, dashes and brackets are ignored. */
    public static Optional<String> normalize(String input) {
        if (input == null) {
            return Optional.empty();
        }
        String digits = input.strip().replaceAll("[\\s\\-().]", "");
        if (digits.startsWith("+251")) {
            digits = digits.substring(4);
        } else if (digits.startsWith("00251")) {
            digits = digits.substring(5);
        } else if (digits.startsWith("251") && digits.length() == 12) {
            digits = digits.substring(3);
        } else if (digits.startsWith("0") && digits.length() == 10) {
            digits = digits.substring(1);
        }
        return MOBILE.matcher(digits).matches() ? Optional.of("+251" + digits) : Optional.empty();
    }

    /** {@code +2519XXXXXXXX} as {@code +2519******XX}: enough to recognise, not enough to copy. */
    public static String masked(String e164) {
        if (e164.length() < 8) {
            return "***";
        }
        return e164.substring(0, 5) + "*".repeat(e164.length() - 7) + e164.substring(e164.length() - 2);
    }

    /** The Keycloak username for a number: its digits, {@code 2519XXXXXXXX}. */
    public static String username(String e164) {
        return e164.substring(1);
    }
}
