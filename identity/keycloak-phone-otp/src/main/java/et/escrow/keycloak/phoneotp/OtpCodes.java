package et.escrow.keycloak.phoneotp;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;

/**
 * One-time codes. Only a salted hash of a code is kept (in the authentication session), so neither a session dump nor a
 * log line can reveal one, and a code is compared in constant time.
 */
public final class OtpCodes {
    private static final SecureRandom RANDOM = new SecureRandom();

    private OtpCodes() {}

    /** A uniformly random code of {@code length} decimal digits, leading zeros allowed. */
    public static String generate(int length) {
        if (length < 4 || length > 10) {
            throw new IllegalArgumentException("code length must be 4..10");
        }
        StringBuilder code = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            code.append(RANDOM.nextInt(10));
        }
        return code.toString();
    }

    /** A fresh random salt, hex. */
    public static String salt() {
        byte[] salt = new byte[16];
        RANDOM.nextBytes(salt);
        return HexFormat.of().formatHex(salt);
    }

    public static String hash(String code, String salt) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(salt.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            return HexFormat.of().formatHex(digest.digest(code.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Whether {@code entered} (spaces ignored) is the code behind {@code expectedHash}. */
    public static boolean matches(String entered, String salt, String expectedHash) {
        if (entered == null || salt == null || expectedHash == null) {
            return false;
        }
        String code = entered.replaceAll("\\s", "");
        if (!code.matches("\\d{4,10}")) {
            return false;
        }
        return MessageDigest.isEqual(
                hash(code, salt).getBytes(StandardCharsets.UTF_8), expectedHash.getBytes(StandardCharsets.UTF_8));
    }
}
