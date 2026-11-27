package et.escrow.keycloak.telegram;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.Optional;

/** The {@code user} field of verified launch data: the Telegram account the Mini App was opened by. */
public record TelegramUser(long id, String firstName, String lastName, String username, String languageCode) {
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Parses the {@code user} JSON; empty when it has no positive numeric {@code id}, or belongs to a bot. */
    public static Optional<TelegramUser> parse(String json) {
        JsonNode node;
        try {
            node = JSON.readTree(json);
        } catch (IOException e) {
            return Optional.empty();
        }
        if (node == null || !node.isObject() || !node.path("id").canConvertToLong() || node.path("is_bot").asBoolean(false)) {
            return Optional.empty();
        }
        long id = node.path("id").asLong();
        if (id <= 0) {
            return Optional.empty();
        }
        return Optional.of(new TelegramUser(
                id, text(node, "first_name"), text(node, "last_name"), text(node, "username"), text(node, "language_code")));
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            return null;
        }
        String text = value.asText().strip();
        return text.length() > 64 ? text.substring(0, 64) : text;
    }

    /** The Keycloak username of this Telegram account. */
    public String keycloakUsername() {
        return "tg-" + id;
    }
}
