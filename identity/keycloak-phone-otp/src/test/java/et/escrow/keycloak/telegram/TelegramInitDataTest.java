package et.escrow.keycloak.telegram;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class TelegramInitDataTest {
    /** A made-up token in the shape BotFather gives; it belongs to no bot. */
    private static final String TOKEN = "1234567890:AAH_test-token-for-unit-tests-only_xyz";

    private static final Instant NOW = Instant.parse("2026-11-27T09:00:00Z");
    private static final Duration HOUR = Duration.ofHours(1);
    private static final String USER =
            "{\"id\":777000123,\"first_name\":\"Hana\",\"last_name\":\"Mekonnen\",\"username\":\"hana_m\",\"language_code\":\"am\"}";

    private static Map<String, String> fields(Instant authDate) {
        Map<String, String> fields = new HashMap<>();
        fields.put("auth_date", Long.toString(authDate.getEpochSecond()));
        fields.put("query_id", "AAHdF6IQAAAAAN0XohDhrOrc");
        fields.put("user", USER);
        fields.put("start_param", "K7QXM-2M9PA");
        return fields;
    }

    private static TelegramInitData.Result verify(String initData) {
        return TelegramInitData.verify(initData, TOKEN, NOW, HOUR);
    }

    @Test
    void launchDataSignedForTheBotIsAccepted() {
        String initData = TelegramInitData.sign(fields(NOW.minusSeconds(30)), TOKEN);
        var valid = assertInstanceOf(TelegramInitData.Result.Valid.class, verify(initData));
        assertEquals(USER, valid.fields().get("user"), "fields come back URL-decoded");
        assertEquals("K7QXM-2M9PA", valid.fields().get("start_param"));
        assertTrue(!valid.fields().containsKey("hash"));
    }

    @Test
    void aKnownTelegramExampleChecksOut() {
        // Built by hand from Telegram's algorithm, not by sign(): the data-check string sorted by key, joined with \n.
        String checkString = "auth_date=" + NOW.getEpochSecond() + "\nuser={\"id\":1}";
        byte[] secret = hmac("WebAppData".getBytes(), TOKEN.getBytes());
        String hash = java.util.HexFormat.of().formatHex(hmac(secret, checkString.getBytes()));
        String initData = "user=%7B%22id%22%3A1%7D&auth_date=" + NOW.getEpochSecond() + "&hash=" + hash;
        assertInstanceOf(TelegramInitData.Result.Valid.class, verify(initData), "field order in the query does not matter");
    }

    @Test
    void anythingAlteredOrSignedForAnotherBotIsRefused() {
        String initData = TelegramInitData.sign(fields(NOW), TOKEN);
        assertRefused(TelegramInitData.Problem.INVALID, TelegramInitData.verify(initData, TOKEN + "x", NOW, HOUR));
        assertRefused(TelegramInitData.Problem.INVALID, verify(initData.replace("777000123", "777000124")));
        assertRefused(TelegramInitData.Problem.INVALID, verify(initData.replaceAll("&hash=[0-9a-f]+", "")));
        assertRefused(TelegramInitData.Problem.INVALID, verify(initData + "&extra=1"));
        assertRefused(TelegramInitData.Problem.INVALID, verify(initData + "&user=x"), "a field given twice");
        assertRefused(TelegramInitData.Problem.INVALID, verify(""));
        assertRefused(TelegramInitData.Problem.INVALID, verify(null));
        assertRefused(TelegramInitData.Problem.INVALID, verify("x".repeat(TelegramInitData.MAX_LENGTH + 1)));
        assertRefused(TelegramInitData.Problem.INVALID, verify("%zz=1&hash=" + "0".repeat(64)));
    }

    @Test
    void oldLaunchDataExpiresAndFutureDataIsRefused() {
        assertRefused(TelegramInitData.Problem.EXPIRED, verify(TelegramInitData.sign(fields(NOW.minus(HOUR).minusSeconds(1)), TOKEN)));
        assertInstanceOf(TelegramInitData.Result.Valid.class, verify(TelegramInitData.sign(fields(NOW.minus(HOUR)), TOKEN)));
        assertInstanceOf(
                TelegramInitData.Result.Valid.class,
                verify(TelegramInitData.sign(fields(NOW.plusSeconds(30)), TOKEN)),
                "a little clock skew is allowed");
        assertRefused(TelegramInitData.Problem.INVALID, verify(TelegramInitData.sign(fields(NOW.plusSeconds(600)), TOKEN)));
        Map<String, String> noDate = fields(NOW);
        noDate.remove("auth_date");
        assertRefused(TelegramInitData.Problem.INVALID, verify(TelegramInitData.sign(noDate, TOKEN)));
        Map<String, String> noUser = fields(NOW);
        noUser.remove("user");
        assertRefused(TelegramInitData.Problem.INVALID, verify(TelegramInitData.sign(noUser, TOKEN)));
    }

    @Test
    void withoutATokenNothingCanBeChecked() {
        String initData = TelegramInitData.sign(fields(NOW), TOKEN);
        assertThrows(IllegalStateException.class, () -> TelegramInitData.verify(initData, " ", NOW, HOUR));
    }

    @Test
    void theUserFieldBecomesAnAccount() {
        TelegramUser user = TelegramUser.parse(USER).orElseThrow();
        assertEquals(new TelegramUser(777000123L, "Hana", "Mekonnen", "hana_m", "am"), user);
        assertEquals("tg-777000123", user.keycloakUsername());
        assertEquals(
                Optional.of(new TelegramUser(5L, null, null, null, null)),
                TelegramUser.parse("{\"id\":5,\"first_name\":\"  \"}"),
                "blank names are no names");
        assertEquals(Optional.empty(), TelegramUser.parse("{\"id\":5,\"is_bot\":true}"), "bots do not sign in");
        assertEquals(Optional.empty(), TelegramUser.parse("{\"id\":\"abc\"}"));
        assertEquals(Optional.empty(), TelegramUser.parse("{\"id\":-5}"));
        assertEquals(Optional.empty(), TelegramUser.parse("{\"first_name\":\"x\"}"));
        assertEquals(Optional.empty(), TelegramUser.parse("not json"));
        assertEquals(Optional.empty(), TelegramUser.parse("[1]"));
        assertEquals(64, TelegramUser.parse("{\"id\":5,\"first_name\":\"" + "a".repeat(100) + "\"}").orElseThrow().firstName().length());
    }

    private static void assertRefused(TelegramInitData.Problem problem, TelegramInitData.Result result) {
        assertRefused(problem, result, null);
    }

    private static void assertRefused(TelegramInitData.Problem problem, TelegramInitData.Result result, String message) {
        var refused = assertInstanceOf(TelegramInitData.Result.Refused.class, result, message);
        assertEquals(problem, refused.problem(), refused.reason());
    }

    private static byte[] hmac(byte[] key, byte[] data) {
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data);
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
