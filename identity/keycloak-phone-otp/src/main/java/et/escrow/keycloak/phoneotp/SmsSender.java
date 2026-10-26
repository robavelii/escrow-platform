package et.escrow.keycloak.phoneotp;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.jboss.logging.Logger;

/** Sends one text message. The text holds a one-time code: no implementation may log it. */
public interface SmsSender {
    /** Thrown when the message was not accepted. The message never contains the text sent or the API key. */
    final class SmsException extends Exception {
        private static final long serialVersionUID = 1L;

        public SmsException(String message) {
            super(message);
        }
    }

    void send(String e164, String text) throws SmsException;

    /**
     * AfroMessage ({@code GET {base}/send}, bearer token). {@code from} (an identifier id) and {@code sender} (an approved
     * sender name) are optional: without them the account's defaults apply. Success is {@code acknowledge: "success"}
     * in the JSON body; anything else, or a non-2xx status, is a failure.
     */
    final class AfroMessage implements SmsSender {
        private static final Pattern ACK = Pattern.compile("\"acknowledge\"\\s*:\\s*\"([a-z]+)\"");
        private static final Logger LOG = Logger.getLogger(AfroMessage.class);

        private final HttpClient http;
        private final URI base;
        private final String apiKey;
        private final String from;
        private final String sender;
        private final Duration timeout;

        public AfroMessage(URI base, String apiKey, String from, String sender, Duration timeout) {
            if (apiKey == null || apiKey.isBlank()) {
                throw new IllegalArgumentException("an AfroMessage API key is required");
            }
            this.base = base;
            this.apiKey = apiKey;
            this.from = blankToNull(from);
            this.sender = blankToNull(sender);
            this.timeout = timeout;
            this.http = HttpClient.newBuilder().connectTimeout(timeout).build();
        }

        @Override
        public void send(String e164, String text) throws SmsException {
            Map<String, String> query = new LinkedHashMap<>();
            if (from != null) {
                query.put("from", from);
            }
            if (sender != null) {
                query.put("sender", sender);
            }
            query.put("to", e164);
            query.put("message", text);
            String encoded = query.entrySet().stream()
                    .map(e -> e.getKey() + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                    .collect(Collectors.joining("&"));
            HttpRequest request = HttpRequest.newBuilder(base.resolve("send?" + encoded))
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Accept", "application/json")
                    .timeout(timeout)
                    .GET()
                    .build();
            HttpResponse<String> response;
            try {
                response = http.send(request, HttpResponse.BodyHandlers.ofString());
            } catch (IOException e) {
                throw new SmsException("AfroMessage unreachable: " + e.getClass().getSimpleName());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new SmsException("interrupted while sending");
            }
            var ack = ACK.matcher(response.body());
            String acknowledge = ack.find() ? ack.group(1) : "none";
            if (response.statusCode() / 100 != 2 || !acknowledge.equals("success")) {
                // The body names the problem (an unknown sender, no credit); it never echoes the message text.
                LOG.warnf("AfroMessage refused an SMS to %s: HTTP %d, acknowledge %s", PhoneNumbers.masked(e164),
                        response.statusCode(), acknowledge);
                throw new SmsException("AfroMessage refused the message (HTTP " + response.statusCode() + ")");
            }
        }

        private static String blankToNull(String value) {
            return value == null || value.isBlank() ? null : value;
        }
    }

    /**
     * Development only: writes the code to the Keycloak log instead of sending it. Chosen explicitly
     * ({@code sms-sender=log}), never as a fallback, and loud about it.
     */
    final class LogOnly implements SmsSender {
        private static final Logger LOG = Logger.getLogger(LogOnly.class);

        @Override
        public void send(String e164, String text) {
            LOG.warnf("DEVELOPMENT ONLY, no SMS sent. To %s: %s", e164, text);
        }
    }
}
