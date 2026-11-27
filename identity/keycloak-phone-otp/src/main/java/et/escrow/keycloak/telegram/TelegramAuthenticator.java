package et.escrow.keycloak.telegram;

import jakarta.ws.rs.core.Response;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import org.jboss.logging.Logger;
import org.keycloak.authentication.AuthenticationFlowContext;
import org.keycloak.authentication.AuthenticationFlowError;
import org.keycloak.authentication.Authenticator;
import org.keycloak.events.Errors;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.RoleModel;
import org.keycloak.models.SingleUseObjectProvider;
import org.keycloak.models.UserModel;

/**
 * Sign-in inside the Telegram Mini App (docs/IDENTITY.md, "Telegram sign-in"). The web app, opened in Telegram, starts
 * the usual authorization request with one extra parameter, {@code tg_init_data}: the Mini App's launch data. Keycloak
 * keeps unknown authorization parameters as {@code client_request_param_*} client notes, which is where this reads it.
 *
 * <ul>
 *   <li>Each launch data signs in once: its hash is kept in Keycloak's single-use store for {@code maxAge}, so the same
 *       data seen again (a logged URL, a link replayed in another browser) is refused. A person who signs out reopens the
 *       Mini App to sign in again.
 *   <li>No launch data: this step is skipped ({@code attempted}), so outside Telegram the phone sign-in runs instead.
 *   <li>Launch data that {@link TelegramInitData} refuses: the attempt ends on an error page, never falls through.
 *   <li>Valid launch data: the customer whose {@code telegram_id} matches, created at the first sign-in with the
 *       {@code customer} role, username {@code tg-<id>} and the names Telegram gives.
 * </ul>
 *
 * There is no phone number on such an account. Escrows do not need one: each side gives its Telebirr number per escrow.
 */
public final class TelegramAuthenticator implements Authenticator {
    static final String TELEGRAM_ID = "telegram_id";
    static final String TELEGRAM_USERNAME = "telegram_username";
    static final String INIT_DATA_NOTE = "client_request_param_tg_init_data";
    private static final Logger LOG = Logger.getLogger(TelegramAuthenticator.class);

    private final String botToken;
    private final Duration maxAge;
    private final String newUserRole;
    private final Clock clock;

    TelegramAuthenticator(String botToken, Duration maxAge, String newUserRole, Clock clock) {
        this.botToken = botToken;
        this.maxAge = maxAge;
        this.newUserRole = newUserRole;
        this.clock = clock;
    }

    @Override
    public void authenticate(AuthenticationFlowContext context) {
        String initData = context.getAuthenticationSession().getClientNote(INIT_DATA_NOTE);
        if (initData == null || initData.isBlank()) {
            context.attempted();
            return;
        }
        // Used once: a retry in the same session cannot sign in on old data.
        context.getAuthenticationSession().removeClientNote(INIT_DATA_NOTE);
        if (botToken == null) {
            LOG.error("telegram-mini-app: no TELEGRAM_BOT_TOKEN; Telegram sign-in is refused until it is set");
            fail(context, AuthenticationFlowError.INTERNAL_ERROR, Errors.INVALID_REQUEST, "telegramLoginUnavailable");
            return;
        }
        switch (TelegramInitData.verify(initData, botToken, clock.instant(), maxAge)) {
            case TelegramInitData.Result.Refused refused -> {
                LOG.infof("telegram-mini-app: launch data refused (%s)", refused.reason());
                fail(
                        context,
                        AuthenticationFlowError.INVALID_CREDENTIALS,
                        Errors.INVALID_USER_CREDENTIALS,
                        refused.problem() == TelegramInitData.Problem.EXPIRED ? "telegramLoginExpired" : "telegramLoginFailed");
            }
            case TelegramInitData.Result.Valid valid -> {
                SingleUseObjectProvider used = context.getSession().singleUseObjects();
                // Kept as long as any copy of this data could still be accepted: up to maxAge after an auth_date that may
                // itself be SKEW ahead of now.
                long keep = maxAge.plus(TelegramInitData.SKEW).toSeconds();
                if (!used.putIfAbsent("telegram-init-data:" + valid.hash(), keep)) {
                    LOG.info("telegram-mini-app: launch data refused (already used)");
                    fail(context, AuthenticationFlowError.INVALID_CREDENTIALS, Errors.INVALID_USER_CREDENTIALS, "telegramLoginExpired");
                    return;
                }
                Optional<TelegramUser> telegramUser = TelegramUser.parse(valid.fields().get("user"));
                if (telegramUser.isEmpty()) {
                    LOG.info("telegram-mini-app: launch data has no usable user");
                    fail(context, AuthenticationFlowError.INVALID_CREDENTIALS, Errors.INVALID_USER_CREDENTIALS, "telegramLoginFailed");
                    return;
                }
                UserModel user = findOrCreate(context.getSession(), context.getRealm(), telegramUser.get());
                context.getEvent().detail("telegram_id", Long.toString(telegramUser.get().id()));
                if (!user.isEnabled()) {
                    context.getEvent().user(user);
                    fail(context, AuthenticationFlowError.USER_DISABLED, Errors.USER_DISABLED, "accountDisabledMessage");
                    return;
                }
                context.setUser(user);
                context.success();
            }
        }
    }

    private void fail(AuthenticationFlowContext context, AuthenticationFlowError error, String event, String message) {
        context.getEvent().error(event);
        Response page = context.form().setError(message).createErrorPage(Response.Status.UNAUTHORIZED);
        context.failure(error, page);
    }

    private UserModel findOrCreate(KeycloakSession session, RealmModel realm, TelegramUser telegram) {
        String id = Long.toString(telegram.id());
        UserModel user = session.users()
                .searchForUserByUserAttributeStream(realm, TELEGRAM_ID, id)
                .findFirst()
                .orElse(null);
        if (user == null) {
            user = session.users().addUser(realm, telegram.keycloakUsername());
            user.setEnabled(true);
            user.setSingleAttribute(TELEGRAM_ID, id);
            RoleModel role = newUserRole == null ? null : realm.getRole(newUserRole);
            if (role != null) {
                user.grantRole(role);
            } else if (newUserRole != null) {
                LOG.errorf("realm %s has no role %s for new Telegram users", realm.getName(), newUserRole);
            }
            LOG.infof("created a customer account for Telegram user %s", id);
        }
        // Names follow the Telegram account; they are what the person chose to show there.
        user.setFirstName(telegram.firstName());
        user.setLastName(telegram.lastName());
        if (telegram.username() == null) {
            user.removeAttribute(TELEGRAM_USERNAME);
        } else {
            user.setSingleAttribute(TELEGRAM_USERNAME, telegram.username());
        }
        return user;
    }

    @Override
    public void action(AuthenticationFlowContext context) {
        context.attempted();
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
