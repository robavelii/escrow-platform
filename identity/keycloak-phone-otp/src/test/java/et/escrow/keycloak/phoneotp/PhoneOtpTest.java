package et.escrow.keycloak.phoneotp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class PhoneOtpTest {
    @Test
    void ethiopianMobileNumbersAreReadAsPeopleTypeThem() {
        for (String typed : List.of("0911223344", "0911 223 344", "911223344", "+251911223344", "251911223344",
                "00251911223344", "(091) 122-3344")) {
            assertEquals(Optional.of("+251911223344"), PhoneNumbers.normalize(typed), typed);
        }
        assertEquals(Optional.of("+251711223344"), PhoneNumbers.normalize("0711223344"), "Safaricom");
        for (String wrong : List.of("", "0111223344", "091122334", "09112233445", "+254711223344", "abc", "+2519112233")) {
            assertEquals(Optional.empty(), PhoneNumbers.normalize(wrong), wrong);
        }
        assertEquals(Optional.empty(), PhoneNumbers.normalize(null));
        assertEquals("+2519******44", PhoneNumbers.masked("+251911223344"));
        assertEquals("251911223344", PhoneNumbers.username("+251911223344"));
    }

    @Test
    void codesAreRandomDigitsAndOnlyTheirHashIsComparable() {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 200; i++) {
            String code = OtpCodes.generate(6);
            assertTrue(code.matches("\\d{6}"), code);
            seen.add(code);
        }
        assertTrue(seen.size() > 190, "codes repeat far too often: " + seen.size());
        String salt = OtpCodes.salt();
        String hash = OtpCodes.hash("042913", salt);
        assertTrue(OtpCodes.matches("042913", salt, hash));
        assertTrue(OtpCodes.matches(" 042 913 ", salt, hash), "spaces are ignored");
        assertFalse(OtpCodes.matches("042914", salt, hash));
        assertFalse(OtpCodes.matches("042913", OtpCodes.salt(), hash), "the salt is part of it");
        assertFalse(OtpCodes.matches("", salt, hash));
        assertFalse(OtpCodes.matches(null, salt, hash));
        assertFalse(hash.contains("042913"));
        assertThrows(IllegalArgumentException.class, () -> OtpCodes.generate(3));
    }

    @Test
    void oneNumberGetsFewCodesAndNotTwoAtOnce() {
        MutableClock clock = new MutableClock(Instant.parse("2026-10-26T09:00:00Z"));
        SendLimiter limiter = new SendLimiter(3, Duration.ofHours(1), Duration.ofSeconds(60), clock);
        assertInstanceOf(SendLimiter.Verdict.Allowed.class, limiter.tryAcquire("+251911223344"));
        SendLimiter.Verdict soon = limiter.tryAcquire("+251911223344");
        assertEquals(new SendLimiter.Verdict.TooSoon(61), soon);
        assertInstanceOf(SendLimiter.Verdict.Allowed.class, limiter.tryAcquire("+251922334455"), "other numbers are apart");
        clock.advance(Duration.ofSeconds(61));
        assertInstanceOf(SendLimiter.Verdict.Allowed.class, limiter.tryAcquire("+251911223344"));
        clock.advance(Duration.ofSeconds(61));
        assertInstanceOf(SendLimiter.Verdict.Allowed.class, limiter.tryAcquire("+251911223344"));
        clock.advance(Duration.ofSeconds(61));
        assertInstanceOf(SendLimiter.Verdict.TooMany.class, limiter.tryAcquire("+251911223344"));
        limiter.release("+251911223344");
        assertInstanceOf(SendLimiter.Verdict.Allowed.class, limiter.tryAcquire("+251911223344"), "a send that failed is given back");
        clock.advance(Duration.ofHours(1));
        assertInstanceOf(SendLimiter.Verdict.Allowed.class, limiter.tryAcquire("+251911223344"), "the window moves on");
    }

    @Test
    void afroMessageGetsTheNumberAndTextAndOnlySuccessCounts() throws Exception {
        List<String> queries = new CopyOnWriteArrayList<>();
        AtomicReference<String> auth = new AtomicReference<>();
        AtomicReference<String> reply = new AtomicReference<>("{\"acknowledge\":\"success\",\"response\":{\"status\":\"Send\"}}");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/send", exchange -> {
            queries.add(URLDecoder.decode(exchange.getRequestURI().getRawQuery(), StandardCharsets.UTF_8));
            auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] body = reply.get().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(reply.get().contains("401") ? 401 : 200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/api/");
            SmsSender sender = new SmsSender.AfroMessage(base, "test-key", "id-1", "Escrow", Duration.ofSeconds(5));
            sender.send("+251911223344", "Your code is 042913");
            assertEquals("Bearer test-key", auth.get());
            assertEquals("from=id-1&sender=Escrow&to=+251911223344&message=Your code is 042913", queries.getFirst());

            reply.set("{\"acknowledge\":\"error\",\"response\":{\"errors\":[\"no credit\"]}}");
            SmsSender.SmsException refused =
                    assertThrows(SmsSender.SmsException.class, () -> sender.send("+251911223344", "Your code is 111111"));
            assertFalse(refused.getMessage().contains("111111"), "the text never reaches an error");
            reply.set("Unauthorized (401-11)");
            assertThrows(SmsSender.SmsException.class, () -> sender.send("+251911223344", "x"));

            SmsSender defaults = new SmsSender.AfroMessage(base, "test-key", "", null, Duration.ofSeconds(5));
            reply.set("{\"acknowledge\":\"success\"}");
            defaults.send("+251911223344", "hi");
            assertEquals("to=+251911223344&message=hi", queries.getLast(), "no identifier or sender: the account's defaults");
        } finally {
            server.stop(0);
        }
        assertThrows(IllegalArgumentException.class,
                () -> new SmsSender.AfroMessage(URI.create("http://x/"), " ", null, null, Duration.ofSeconds(1)));
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration by) {
            now = now.plus(by);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }
    }
}
