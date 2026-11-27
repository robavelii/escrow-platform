package et.escrow.keycloak.telegram;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * The launch data Telegram gives a Mini App ({@code Telegram.WebApp.initData}), checked as Telegram documents it
 * (core.telegram.org/bots/webapps#validating-data-received-via-the-mini-app):
 *
 * <ol>
 *   <li>The data-check string is every field except {@code hash}, as {@code key=value} lines sorted by key.
 *   <li>The secret key is HMAC-SHA256 of the bot token, keyed with the constant {@code "WebAppData"}.
 *   <li>{@code hash} must be the hex HMAC-SHA256 of the data-check string under that secret key.
 * </ol>
 *
 * Only the bot's own token can produce a valid hash, so valid data means Telegram vouches for the {@code user} field.
 * {@code auth_date} must be recent, because the data stays the same for as long as the Mini App is open.
 */
public final class TelegramInitData {
    /** Larger launch data is refused before any work: real data is well under 2 KB. */
    static final int MAX_LENGTH = 4096;

    /** Clock skew tolerated for an {@code auth_date} slightly in the future. */
    static final Duration SKEW = Duration.ofMinutes(1);

    private TelegramInitData() {}

    /** Why launch data was refused. */
    public enum Problem {
        /** Missing, malformed, or the hash does not match: not from Telegram for this bot. */
        INVALID,
        /** Genuine but older than the allowed age: the person should reopen the Mini App. */
        EXPIRED
    }

    /** The outcome: the verified fields, or why they were refused. */
    public sealed interface Result {
        /** [hash] identifies this launch data, for refusing a second use of it. */
        record Valid(Map<String, String> fields, String hash) implements Result {}

        record Refused(Problem problem, String reason) implements Result {}
    }

    /**
     * Checks [initData] against [botToken]. The returned fields are URL-decoded; {@code user} is still JSON.
     *
     * @param maxAge how old {@code auth_date} may be
     */
    public static Result verify(String initData, String botToken, Instant now, Duration maxAge) {
        if (initData == null || initData.isBlank() || initData.length() > MAX_LENGTH) {
            return refused("missing or too long");
        }
        if (botToken == null || botToken.isBlank()) {
            throw new IllegalStateException("no bot token");
        }
        Map<String, String> fields = new TreeMap<>();
        for (String pair : initData.split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) {
                return refused("a field without a name or value");
            }
            String key;
            String value;
            try {
                key = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
                value = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                return refused("bad URL encoding");
            }
            if (fields.put(key, value) != null) {
                return refused("field " + key + " given twice");
            }
        }
        String hash = fields.remove("hash");
        if (hash == null || !hash.matches("[0-9a-f]{64}")) {
            return refused("no hash");
        }
        String checkString = fields.entrySet().stream()
                .map(e -> e.getKey() + "=" + e.getValue())
                .collect(Collectors.joining("\n"));
        byte[] secret = hmac("WebAppData".getBytes(StandardCharsets.UTF_8), botToken.getBytes(StandardCharsets.UTF_8));
        byte[] expected = hmac(secret, checkString.getBytes(StandardCharsets.UTF_8));
        if (!MessageDigest.isEqual(expected, HexFormat.of().parseHex(hash))) {
            return refused("hash does not match");
        }
        long authDate;
        try {
            authDate = Long.parseLong(fields.getOrDefault("auth_date", ""));
        } catch (NumberFormatException e) {
            return refused("no auth_date");
        }
        Instant issued = Instant.ofEpochSecond(authDate);
        if (issued.isAfter(now.plus(SKEW))) {
            return refused("auth_date in the future");
        }
        if (issued.plus(maxAge).isBefore(now)) {
            return new Result.Refused(Problem.EXPIRED, "auth_date " + issued + " is older than " + maxAge);
        }
        if (!fields.containsKey("user")) {
            return refused("no user");
        }
        return new Result.Valid(Map.copyOf(fields), hash);
    }

    /** Signs [fields] as Telegram would, for tests and local development: the launch data string, hash included. */
    static String sign(Map<String, String> fields, String botToken) {
        Map<String, String> sorted = new TreeMap<>(fields);
        String checkString = sorted.entrySet().stream()
                .map(e -> e.getKey() + "=" + e.getValue())
                .collect(Collectors.joining("\n"));
        byte[] secret = hmac("WebAppData".getBytes(StandardCharsets.UTF_8), botToken.getBytes(StandardCharsets.UTF_8));
        String hash = HexFormat.of().formatHex(hmac(secret, checkString.getBytes(StandardCharsets.UTF_8)));
        return sorted.entrySet().stream()
                        .map(e -> encode(e.getKey()) + "=" + encode(e.getValue()))
                        .collect(Collectors.joining("&"))
                + "&hash=" + hash;
    }

    private static String encode(String value) {
        return java.net.URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static Result refused(String reason) {
        return new Result.Refused(Problem.INVALID, reason);
    }

    private static byte[] hmac(byte[] key, byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data);
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException("HmacSHA256 is unavailable", e);
        }
    }
}
