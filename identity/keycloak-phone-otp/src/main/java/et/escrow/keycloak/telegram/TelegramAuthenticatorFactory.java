package et.escrow.keycloak.telegram;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import org.jboss.logging.Logger;
import org.keycloak.Config;
import org.keycloak.authentication.Authenticator;
import org.keycloak.authentication.AuthenticatorFactory;
import org.keycloak.models.AuthenticationExecutionModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.provider.ProviderConfigProperty;

/**
 * Registers the {@code telegram-mini-app} authenticator. Configured per Keycloak node:
 *
 * <table>
 *   <tr><td>{@code TELEGRAM_BOT_TOKEN} or {@code --spi-authenticator--telegram-mini-app--bot-token}</td>
 *       <td>The bot whose Mini App signs people in. Without it, Telegram sign-in is refused (phone sign-in still works).</td></tr>
 *   <tr><td>{@code --spi-authenticator--telegram-mini-app--max-age}</td>
 *       <td>Seconds launch data stays usable after the Mini App opened; default 600. Each launch data signs in once anyway.</td></tr>
 *   <tr><td>{@code --spi-authenticator--telegram-mini-app--new-user-role}</td><td>Default {@code customer}.</td></tr>
 * </table>
 */
public final class TelegramAuthenticatorFactory implements AuthenticatorFactory {
    public static final String ID = "telegram-mini-app";
    private static final Logger LOG = Logger.getLogger(TelegramAuthenticatorFactory.class);
    private static final AuthenticationExecutionModel.Requirement[] REQUIREMENTS = {
        AuthenticationExecutionModel.Requirement.ALTERNATIVE, AuthenticationExecutionModel.Requirement.DISABLED
    };

    private String botToken;
    private Duration maxAge;
    private String newUserRole;

    @Override
    public void init(Config.Scope config) {
        String token = config.get("bot-token");
        if (token == null || token.isBlank()) {
            token = System.getenv("TELEGRAM_BOT_TOKEN");
        }
        botToken = token == null || token.isBlank() ? null : token.strip();
        maxAge = Duration.ofSeconds(config.getInt("max-age", 600));
        if (maxAge.isNegative() || maxAge.isZero()) {
            throw new IllegalArgumentException("max-age must be positive");
        }
        newUserRole = config.get("new-user-role", "customer");
        if (botToken == null) {
            LOG.warn("telegram-mini-app: no TELEGRAM_BOT_TOKEN; customers cannot sign in from the Telegram Mini App");
        }
    }

    @Override
    public Authenticator create(KeycloakSession session) {
        return new TelegramAuthenticator(botToken, maxAge, newUserRole, Clock.systemUTC());
    }

    @Override
    public String getId() {
        return ID;
    }

    @Override
    public String getDisplayType() {
        return "Telegram Mini App";
    }

    @Override
    public String getReferenceCategory() {
        return "telegram";
    }

    @Override
    public boolean isConfigurable() {
        return true;
    }

    @Override
    public AuthenticationExecutionModel.Requirement[] getRequirementChoices() {
        return REQUIREMENTS;
    }

    @Override
    public boolean isUserSetupAllowed() {
        return false;
    }

    @Override
    public String getHelpText() {
        return "Signs a customer in from the Telegram Mini App, with the launch data Telegram signed for the bot "
                + "(authorization parameter tg_init_data). Skipped when there is none. Creates the customer on first sign-in.";
    }

    /** The authentication reference (amr) the flow records for this step, as for the built-in authenticators. */
    @Override
    public List<ProviderConfigProperty> getConfigProperties() {
        ProviderConfigProperty reference = new ProviderConfigProperty();
        reference.setName("default.reference.value");
        reference.setLabel("Authentication reference (amr)");
        reference.setType(ProviderConfigProperty.STRING_TYPE);
        reference.setDefaultValue("telegram");
        ProviderConfigProperty maxAgeProperty = new ProviderConfigProperty();
        maxAgeProperty.setName("default.reference.maxAge");
        maxAgeProperty.setLabel("Reference max age (seconds)");
        maxAgeProperty.setType(ProviderConfigProperty.STRING_TYPE);
        return List.of(reference, maxAgeProperty);
    }

    @Override
    public void postInit(KeycloakSessionFactory factory) {}

    @Override
    public void close() {}
}
