package et.escrow.keycloak.phoneotp;

import jakarta.ws.rs.core.MultivaluedMap;
import java.io.IOException;
import java.text.MessageFormat;
import java.time.Clock;
import java.util.Locale;
import java.util.Optional;
import java.util.Properties;
import org.jboss.logging.Logger;
import org.keycloak.authentication.AuthenticationFlowContext;
import org.keycloak.authentication.AuthenticationFlowError;
import org.keycloak.authentication.Authenticator;
import org.keycloak.events.Errors;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.RoleModel;
import org.keycloak.models.UserModel;
import org.keycloak.sessions.AuthenticationSessionModel;
import org.keycloak.theme.Theme;

/**
 * Customer sign-in with a phone number and a one-time SMS code (docs/IDENTITY.md). Two forms: the number, then the code.
 *
 * <ul>
 *   <li>The code is generated here, sent by {@link SmsSender}, and only its salted hash is kept, in the authentication
 *       session. It expires after {@code codeTtl}, and {@code maxAttempts} wrong tries end the attempt.
 *   <li>Sends are limited per number across logins ({@link SendLimiter}) and per login attempt.
 *   <li>A customer account is created only once a code is right: an unverified number never becomes a user. It is
 *       named by the number and holds {@code phone_number} (E.164) and {@code phone_number_verified}.
 *   <li>A number that matches no one and a wrong code read the same to the person typing, so the forms reveal nothing
 *       about who has an account.
 * </ul>
 */
public final class PhoneOtpAuthenticator implements Authenticator {
    static final String PHONE_ATTRIBUTE = "phone_number";
    static final String VERIFIED_ATTRIBUTE = "phone_number_verified";

    private static final String NOTE_PHONE = "phone-otp.phone";
    private static final String NOTE_SALT = "phone-otp.salt";
    private static final String NOTE_HASH = "phone-otp.hash";
    private static final String NOTE_EXPIRES = "phone-otp.expires";
    private static final String NOTE_ATTEMPTS = "phone-otp.attempts";
    private static final String NOTE_SENDS = "phone-otp.sends";
    private static final String PHONE_FORM = "phone-otp-phone.ftl";
    private static final String CODE_FORM = "phone-otp-code.ftl";
    private static final Logger LOG = Logger.getLogger(PhoneOtpAuthenticator.class);

    private final PhoneOtpSettings settings;
    private final SmsSender sms;
    private final SendLimiter limiter;
    private final Clock clock;

    PhoneOtpAuthenticator(PhoneOtpSettings settings, SmsSender sms, SendLimiter limiter, Clock clock) {
        this.settings = settings;
        this.sms = sms;
        this.limiter = limiter;
        this.clock = clock;
    }

    @Override
    public void authenticate(AuthenticationFlowContext context) {
        String hint = context.getAuthenticationSession().getClientNote("login_hint");
        String phone = hint == null ? null : PhoneNumbers.normalize(hint).orElse(null);
        context.challenge(phoneForm(context, phone, null));
    }

    @Override
    public void action(AuthenticationFlowContext context) {
        MultivaluedMap<String, String> form = context.getHttpRequest().getDecodedFormParameters();
        AuthenticationSessionModel auth = context.getAuthenticationSession();
        if (form.containsKey("restart")) {
            clear(auth);
            context.challenge(phoneForm(context, null, null));
        } else if (form.containsKey("phone") || auth.getAuthNote(NOTE_PHONE) == null) {
            Optional<String> phone = PhoneNumbers.normalize(form.getFirst("phone"));
            if (phone.isEmpty()) {
                context.challenge(phoneForm(context, null, "phoneOtpInvalidNumber"));
                return;
            }
            clear(auth);
            sendCode(context, phone.get());
        } else if (form.containsKey("resend")) {
            sendCode(context, auth.getAuthNote(NOTE_PHONE));
        } else {
            checkCode(context, form.getFirst("code"));
        }
    }

    private void sendCode(AuthenticationFlowContext context, String phone) {
        AuthenticationSessionModel auth = context.getAuthenticationSession();
        int sends = intNote(auth, NOTE_SENDS);
        if (sends >= settings.maxSendsPerLogin()) {
            clear(auth);
            context.challenge(phoneForm(context, phone, "phoneOtpTooManySends"));
            return;
        }
        switch (limiter.tryAcquire(phone)) {
            case SendLimiter.Verdict.TooSoon soon -> {
                Object[] wait = {soon.waitSeconds()};
                if (auth.getAuthNote(NOTE_HASH) != null && phone.equals(auth.getAuthNote(NOTE_PHONE))) {
                    context.challenge(codeForm(context, phone, "phoneOtpWaitBeforeResend", wait));
                } else {
                    context.challenge(phoneForm(context, phone, "phoneOtpWaitBeforeResend", wait));
                }
                return;
            }
            case SendLimiter.Verdict.TooMany tooMany -> {
                clear(auth);
                context.challenge(phoneForm(context, phone, "phoneOtpTooManySends"));
                return;
            }
            case SendLimiter.Verdict.Allowed allowed -> {}
        }
        String code = OtpCodes.generate(settings.codeLength());
        String salt = OtpCodes.salt();
        try {
            sms.send(phone, smsText(context, code));
        } catch (SmsSender.SmsException e) {
            limiter.release(phone);
            LOG.warnf("no sign-in code sent to %s: %s", PhoneNumbers.masked(phone), e.getMessage());
            context.challenge(phoneForm(context, phone, "phoneOtpSendFailed"));
            return;
        }
        auth.setAuthNote(NOTE_PHONE, phone);
        auth.setAuthNote(NOTE_SALT, salt);
        auth.setAuthNote(NOTE_HASH, OtpCodes.hash(code, salt));
        auth.setAuthNote(NOTE_EXPIRES, Long.toString(clock.instant().plus(settings.codeTtl()).getEpochSecond()));
        auth.setAuthNote(NOTE_ATTEMPTS, "0");
        auth.setAuthNote(NOTE_SENDS, Integer.toString(sends + 1));
        context.getEvent().detail("phone", PhoneNumbers.masked(phone));
        context.challenge(codeForm(context, phone, null));
    }

    private void checkCode(AuthenticationFlowContext context, String entered) {
        AuthenticationSessionModel auth = context.getAuthenticationSession();
        String phone = auth.getAuthNote(NOTE_PHONE);
        String hash = auth.getAuthNote(NOTE_HASH);
        if (hash == null) {
            context.challenge(phoneForm(context, phone, null));
            return;
        }
        if (clock.instant().getEpochSecond() > Long.parseLong(auth.getAuthNote(NOTE_EXPIRES))) {
            auth.removeAuthNote(NOTE_HASH);
            context.challenge(codeForm(context, phone, "phoneOtpExpired"));
            return;
        }
        int attempts = intNote(auth, NOTE_ATTEMPTS) + 1;
        auth.setAuthNote(NOTE_ATTEMPTS, Integer.toString(attempts));
        if (!OtpCodes.matches(entered, auth.getAuthNote(NOTE_SALT), hash)) {
            context.getEvent().detail("phone", PhoneNumbers.masked(phone)).error(Errors.INVALID_USER_CREDENTIALS);
            if (attempts >= settings.maxAttempts()) {
                clear(auth);
                context.failureChallenge(
                        AuthenticationFlowError.INVALID_CREDENTIALS, phoneForm(context, phone, "phoneOtpTooManyAttempts"));
            } else {
                context.failureChallenge(
                        AuthenticationFlowError.INVALID_CREDENTIALS, codeForm(context, phone, "phoneOtpWrongCode"));
            }
            return;
        }
        UserModel user = findOrCreate(context.getSession(), context.getRealm(), phone);
        if (!user.isEnabled()) {
            clear(auth);
            context.getEvent().user(user).error(Errors.USER_DISABLED);
            context.failureChallenge(AuthenticationFlowError.USER_DISABLED, phoneForm(context, null, "accountDisabledMessage"));
            return;
        }
        clear(auth);
        context.setUser(user);
        context.success();
    }

    private UserModel findOrCreate(KeycloakSession session, RealmModel realm, String phone) {
        Optional<UserModel> existing = session.users()
                .searchForUserByUserAttributeStream(realm, PHONE_ATTRIBUTE, phone)
                .findFirst()
                .or(() -> Optional.ofNullable(session.users().getUserByUsername(realm, PhoneNumbers.username(phone))));
        if (existing.isPresent()) {
            UserModel user = existing.get();
            if (!"true".equals(user.getFirstAttribute(VERIFIED_ATTRIBUTE))) {
                user.setSingleAttribute(PHONE_ATTRIBUTE, phone);
                user.setSingleAttribute(VERIFIED_ATTRIBUTE, "true");
            }
            return user;
        }
        UserModel user = session.users().addUser(realm, PhoneNumbers.username(phone));
        user.setEnabled(true);
        user.setSingleAttribute(PHONE_ATTRIBUTE, phone);
        user.setSingleAttribute(VERIFIED_ATTRIBUTE, "true");
        RoleModel role = settings.newUserRole() == null ? null : realm.getRole(settings.newUserRole());
        if (role != null) {
            user.grantRole(role);
        } else if (settings.newUserRole() != null) {
            LOG.errorf("realm %s has no role %s for new phone users", realm.getName(), settings.newUserRole());
        }
        LOG.infof("created a customer account for %s", PhoneNumbers.masked(phone));
        return user;
    }

    /** The SMS, in the person's language: "phoneOtpSms" from the login theme's messages, with the code and its life. */
    private String smsText(AuthenticationFlowContext context, String code) {
        Locale locale = context.getSession().getContext().resolveLocale(null);
        String pattern = null;
        try {
            Properties messages = context.getSession().theme().getTheme(Theme.Type.LOGIN).getMessages(locale);
            pattern = messages.getProperty("phoneOtpSms");
        } catch (IOException e) {
            LOG.warn("login theme messages unavailable; sending the SMS in English", e);
        }
        if (pattern == null) {
            pattern = "Your sign-in code is {0}. It expires in {1} minutes. Never share it.";
        }
        return new MessageFormat(pattern, locale).format(new Object[] {code, settings.codeTtl().toMinutes()});
    }

    private jakarta.ws.rs.core.Response phoneForm(
            AuthenticationFlowContext context, String phone, String error, Object... parameters) {
        var forms = context.form().setAttribute("phone", phone == null ? "" : phone);
        if (error != null) {
            forms.setError(error, parameters);
        }
        return forms.createForm(PHONE_FORM);
    }

    private jakarta.ws.rs.core.Response codeForm(
            AuthenticationFlowContext context, String phone, String error, Object... parameters) {
        var forms = context.form()
                .setAttribute("phone", PhoneNumbers.masked(phone))
                .setAttribute("codeLength", settings.codeLength());
        if (error != null) {
            forms.setError(error, parameters);
        }
        return forms.createForm(CODE_FORM);
    }

    private static int intNote(AuthenticationSessionModel auth, String note) {
        String value = auth.getAuthNote(note);
        return value == null ? 0 : Integer.parseInt(value);
    }

    private static void clear(AuthenticationSessionModel auth) {
        for (String note : new String[] {NOTE_PHONE, NOTE_SALT, NOTE_HASH, NOTE_EXPIRES, NOTE_ATTEMPTS}) {
            auth.removeAuthNote(note);
        }
    }

    @Override
    public boolean requiresUser() {
        return false;
    }

    @Override
    public boolean configuredFor(KeycloakSession session, RealmModel realm, UserModel user) {
        return true;
    }

    @Override
    public void setRequiredActions(KeycloakSession session, RealmModel realm, UserModel user) {}

    @Override
    public void close() {}
}
