package et.escrow.keycloak.phoneotp;

import java.net.URI;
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
 * Registers the {@code phone-otp} authenticator. Configured per Keycloak node, from SPI options
 * ({@code --spi-authenticator--phone-otp--<option>=…}) or, for the secrets and the sender, these environment variables:
 *
 * <table>
 *   <tr><td>{@code AFROMESSAGE_API_KEY}</td><td>required unless {@code PHONE_OTP_SMS_SENDER=log}</td></tr>
 *   <tr><td>{@code AFROMESSAGE_IDENTIFIER_ID}, {@code AFROMESSAGE_SENDER}</td><td>optional: the account's defaults otherwise</td></tr>
 *   <tr><td>{@code PHONE_OTP_SMS_SENDER}</td><td>{@code afromessage} (default) or {@code log}: development only, writes codes to the log</td></tr>
 * </table>
 *
 * Without a key Keycloak still starts, but the form says the code could not be sent: no silent fallback to anything.
 */
public final class PhoneOtpAuthenticatorFactory implements AuthenticatorFactory {
    public static final String ID = "phone-otp";
    private static final Logger LOG = Logger.getLogger(PhoneOtpAuthenticatorFactory.class);
    private static final AuthenticationExecutionModel.Requirement[] REQUIREMENTS = {
        AuthenticationExecutionModel.Requirement.REQUIRED, AuthenticationExecutionModel.Requirement.ALTERNATIVE,
        AuthenticationExecutionModel.Requirement.DISABLED
    };

    private PhoneOtpSettings settings;
    private SmsSender sms;
    private SendLimiter limiter;

    @Override
    public void init(Config.Scope config) {
        settings = new PhoneOtpSettings(
                config.getInt("code-length", 6),
                Duration.ofSeconds(config.getInt("code-ttl", 300)),
                config.getInt("max-attempts", 5),
                config.getInt("max-sends-per-login", 3),
                config.get("new-user-role", "customer"));
        limiter = new SendLimiter(
                config.getInt("max-sends-per-hour", 5),
                Duration.ofHours(1),
                Duration.ofSeconds(config.getInt("resend-after", 60)),
                Clock.systemUTC());
        String kind = option(config, "sms-sender", "PHONE_OTP_SMS_SENDER", "afromessage");
        String apiKey = option(config, "api-key", "AFROMESSAGE_API_KEY", null);
        if ("log".equals(kind)) {
            LOG.warn("phone-otp: sms-sender=log; codes go to the log, not to phones. Development only.");
            sms = new SmsSender.LogOnly();
        } else if (apiKey == null || apiKey.isBlank()) {
            LOG.error("phone-otp: no AFROMESSAGE_API_KEY; customers cannot sign in by phone until it is set");
            sms = (phone, text) -> {
                throw new SmsSender.SmsException("no SMS sender configured");
            };
        } else {
            sms = new SmsSender.AfroMessage(
                    URI.create(option(config, "base-url", "AFROMESSAGE_BASE_URL", "https://api.afromessage.com/api/")),
                    apiKey,
                    option(config, "identifier-id", "AFROMESSAGE_IDENTIFIER_ID", null),
                    option(config, "sender", "AFROMESSAGE_SENDER", null),
                    Duration.ofSeconds(10));
        }
    }

    private static String option(Config.Scope config, String name, String env, String fallback) {
        String value = config.get(name);
        if (value == null || value.isBlank()) {
            value = System.getenv(env);
        }
        return value == null || value.isBlank() ? fallback : value;
    }

    @Override
    public Authenticator create(KeycloakSession session) {
        return new PhoneOtpAuthenticator(settings, sms, limiter, Clock.systemUTC());
    }

    @Override
    public String getId() {
        return ID;
    }

    @Override
    public String getDisplayType() {
        return "Phone number and SMS code";
    }

    @Override
    public String getReferenceCategory() {
        return "sms";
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
        return "Signs a customer in with their Ethiopian mobile number and a one-time code sent by SMS (AfroMessage). "
                + "Creates the customer on their first verified sign-in.";
    }

    /** The authentication reference (amr) the flow records for this step, as for the built-in authenticators. */
    @Override
    public List<ProviderConfigProperty> getConfigProperties() {
        ProviderConfigProperty reference = new ProviderConfigProperty();
        reference.setName("default.reference.value");
        reference.setLabel("Authentication reference (amr)");
        reference.setType(ProviderConfigProperty.STRING_TYPE);
        reference.setDefaultValue("sms");
        ProviderConfigProperty maxAge = new ProviderConfigProperty();
        maxAge.setName("default.reference.maxAge");
        maxAge.setLabel("Reference max age (seconds)");
        maxAge.setType(ProviderConfigProperty.STRING_TYPE);
        return List.of(reference, maxAge);
    }

    @Override
    public void postInit(KeycloakSessionFactory factory) {}

    @Override
    public void close() {}
}
