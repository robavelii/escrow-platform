package et.escrow.identity

import et.escrow.audit.AuditTrail
import et.escrow.shared.Ids
import org.springframework.core.MethodParameter
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.support.WebDataBinderFactory
import org.springframework.web.context.request.NativeWebRequest
import org.springframework.web.method.support.HandlerMethodArgumentResolver
import org.springframework.web.method.support.ModelAndViewContainer
import java.util.UUID

/** What a signed-in person may do. Comes from the token's realm roles, as Keycloak issued them. */
enum class Role(
    /** The realm role in the token. */
    val realmRole: String,
) {
    /** Buys and sells through escrow, on core-api. */
    CUSTOMER("customer"),

    /** Works the back-office, on admin-api, and only after a second factor. */
    OPERATOR("operator"),
    ;

    val authority: String get() = "ROLE_$name"

    companion object {
        fun ofRealmRole(role: String): Role? = entries.firstOrNull { it.realmRole == role }
    }
}

/** The person behind the current request: our id for them, what the token lets them do, and how they signed in. */
data class CurrentUser(
    val id: UUID,
    val roles: Set<Role>,
    /** The token shows a second factor (TOTP, a security key). */
    val mfa: Boolean,
) {
    /** How this person appears in the audit trail, approvals and escrow parties. */
    val actor: String get() = "user:$id"
}

/**
 * The users we know, keyed by the token issuer and subject. A person gets an id the first time a valid token for them
 * reaches the API; the id never changes, even if Keycloak's own user is renamed.
 */
@Service
class Users(
    private val jdbc: JdbcClient,
    private val ids: Ids,
    private val audit: AuditTrail,
    private val profiles: Profiles,
) {
    private data class Known(
        val id: UUID,
        val fromToken: Profiles.FromToken,
    )

    /**
     * The user for this verified token, created on first sight. Every authenticated request comes through here, so the
     * common case, a user we already know, is one indexed read; only a first sight, or a token whose phone number or
     * (operator) username changed, writes.
     */
    @Transactional
    fun current(
        jwt: Jwt,
        tokens: TokenRules,
    ): CurrentUser {
        val issuer = jwt.issuer?.toString() ?: throw IllegalArgumentException("the token has no issuer")
        val subject = jwt.subject ?: throw IllegalArgumentException("the token has no subject")
        val known = find(issuer, subject)
        val userId = known?.id ?: register(issuer, subject)
        val roles = tokens.roles(jwt)
        val telegramId =
            runCatching {
                (jwt.claims["telegram_id"] as? Number)?.toLong() ?: jwt.getClaimAsString("telegram_id")?.toLong()
            }.getOrNull()
        val fromToken =
            Profiles.clean(
                Profiles.FromToken(
                    phoneNumber = jwt.getClaimAsString("phone_number"),
                    username = jwt.getClaimAsString("preferred_username")?.takeIf { Role.OPERATOR in roles },
                    telegramId = telegramId,
                    telegramName = jwt.getClaimAsString("name")?.takeIf { telegramId != null },
                ),
            )
        if (known == null || known.fromToken != fromToken) profiles.recordFromToken(userId, fromToken)
        return CurrentUser(userId, roles, tokens.hasMfa(jwt))
    }

    private fun find(
        issuer: String,
        subject: String,
    ): Known? =
        jdbc
            .sql(
                """
                SELECT u.id, p.phone_number, p.username, p.telegram_id, p.telegram_name
                FROM users u LEFT JOIN user_profiles p ON p.user_id = u.id
                WHERE u.issuer = :issuer AND u.subject = :subject
                """.trimIndent(),
            ).param("issuer", issuer)
            .param("subject", subject)
            .query { rs, _ ->
                Known(
                    rs.getObject("id", UUID::class.java),
                    Profiles.FromToken(
                        rs.getString("phone_number"),
                        rs.getString("username"),
                        rs.getObject("telegram_id") as Long?,
                        rs.getString("telegram_name"),
                    ),
                )
            }.optional()
            .orElse(null)

    /** Creates the user; a concurrent first request for the same person wins and both get its id. */
    private fun register(
        issuer: String,
        subject: String,
    ): UUID {
        val id = ids.next()
        val created =
            jdbc
                .sql("INSERT INTO users (id, issuer, subject) VALUES (:id, :issuer, :subject) ON CONFLICT (issuer, subject) DO NOTHING")
                .param("id", id)
                .param("issuer", issuer)
                .param("subject", subject)
                .update() == 1
        if (!created) return find(issuer, subject)!!.id
        audit.record(ENTITY, id.toString(), "user:$id", "REGISTERED")
        return id
    }

    companion object {
        const val ENTITY = "user"
    }
}

/** The person behind the current request, from its verified token. Only routes behind a token rule have one. */
@Component
class CurrentUsers(
    private val users: Users,
    private val tokens: TokenRules,
) {
    fun current(): CurrentUser {
        val authentication =
            SecurityContextHolder.getContext().authentication as? JwtAuthenticationToken
                ?: throw IllegalStateException("no verified token on this request")
        return users.current(authentication.token, tokens)
    }
}

/** Lets a controller take a [CurrentUser] parameter, for endpoints not generated from a spec. */
@Component
class CurrentUserResolver(
    private val currentUsers: CurrentUsers,
) : HandlerMethodArgumentResolver {
    override fun supportsParameter(parameter: MethodParameter) = parameter.parameterType == CurrentUser::class.java

    override fun resolveArgument(
        parameter: MethodParameter,
        mavContainer: ModelAndViewContainer?,
        webRequest: NativeWebRequest,
        binderFactory: WebDataBinderFactory?,
    ): CurrentUser = currentUsers.current()
}
