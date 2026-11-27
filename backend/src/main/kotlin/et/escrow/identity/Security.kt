package et.escrow.identity

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.annotation.Order
import org.springframework.security.authorization.AuthorizationDecision
import org.springframework.security.authorization.AuthorizationDeniedException
import org.springframework.security.authorization.AuthorizationManager
import org.springframework.security.authorization.AuthorizationResult
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.core.Authentication
import org.springframework.security.core.AuthenticationException
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator
import org.springframework.security.oauth2.core.OAuth2Error
import org.springframework.security.oauth2.core.OAuth2TokenValidator
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult
import org.springframework.security.oauth2.jwt.BadJwtException
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.oauth2.jwt.JwtDecoders
import org.springframework.security.oauth2.jwt.JwtValidators
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder
import org.springframework.security.oauth2.jwt.SupplierJwtDecoder
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import org.springframework.security.web.AuthenticationEntryPoint
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.access.AccessDeniedHandler
import org.springframework.security.web.access.intercept.RequestAuthorizationContext
import org.springframework.stereotype.Component
import org.springframework.web.method.support.HandlerMethodArgumentResolver
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer
import tools.jackson.databind.json.JsonMapper
import java.util.function.Supplier

/**
 * What a token must show for each API (IMPLEMENTATION_PLAN §4.4 and §7). Every rule needs a token Keycloak signed for
 * our audience ([JwtDecoders]); on top of that:
 *
 * - **core-api** (`/v1/`): the `customer` role, from one of the customer clients.
 * - **admin-api** (`/admin/v1/`): the `operator` role, from the back-office client, with a second factor in `amr`
 *   (TOTP or a security key). A password alone is refused with RFC 9470's `insufficient_user_authentication`.
 *
 * The client a token was issued to (`azp`) is checked too, so a token minted for one app never opens the other API.
 */
@Component
class TokenRules(
    @Value("\${identity.customer-clients:escrow-web}") customerClientList: String,
    @Value("\${identity.operator-clients:escrow-backoffice}") operatorClientList: String,
    @Value("\${identity.mfa-methods:otp,hwk,swk}") mfaMethodList: String,
) {
    private val customerClients = list(customerClientList)
    private val operatorClients = list(operatorClientList)
    private val mfaMethods = list(mfaMethodList)

    fun roles(jwt: Jwt): Set<Role> = realmRoles(jwt).mapNotNull(Role::ofRealmRole).toSet()

    fun hasMfa(jwt: Jwt): Boolean = jwt.getClaimAsStringList("amr").orEmpty().any { it in mfaMethods }

    val customer: AuthorizationManager<RequestAuthorizationContext> =
        rule { jwt -> decide(jwt, Role.CUSTOMER, customerClients, mfa = false) }

    val operator: AuthorizationManager<RequestAuthorizationContext> =
        rule { jwt -> decide(jwt, Role.OPERATOR, operatorClients, mfa = true) }

    private fun decide(
        jwt: Jwt,
        role: Role,
        clients: Set<String>,
        mfa: Boolean,
    ): AuthorizationResult =
        when {
            role !in roles(jwt) || jwt.getClaimAsString("azp") !in clients -> AuthorizationDecision(false)
            mfa && !hasMfa(jwt) -> MfaRequired
            else -> AuthorizationDecision(true)
        }

    private fun rule(decide: (Jwt) -> AuthorizationResult) =
        object : AuthorizationManager<RequestAuthorizationContext> {
            override fun authorize(
                authentication: Supplier<out Authentication?>,
                context: RequestAuthorizationContext,
            ): AuthorizationResult {
                val token = authentication.get() as? JwtAuthenticationToken ?: return AuthorizationDecision(false)
                return decide(token.token)
            }
        }

    /** The token is valid and has the role, but no second factor. */
    object MfaRequired : AuthorizationDecision(false)

    companion object {
        fun realmRoles(jwt: Jwt): List<String> {
            val access = jwt.getClaimAsMap("realm_access") ?: return emptyList()
            return (access["roles"] as? Collection<*>).orEmpty().filterIsInstance<String>()
        }

        private fun list(text: String) =
            text
                .split(',')
                .map(String::trim)
                .filter(String::isNotEmpty)
                .toSet()
    }
}

/**
 * Builds the token decoder: Keycloak's keys and issuer from its discovery document (fetched on first use, so the app
 * starts while Keycloak is down), the token's lifetime, and our audience. Without an issuer configured, every token
 * is refused.
 */
object Tokens {
    fun decoder(
        issuer: String,
        audience: String,
    ): JwtDecoder {
        if (issuer.isBlank()) return JwtDecoder { throw BadJwtException("no token issuer is configured") }
        return SupplierJwtDecoder {
            (JwtDecoders.fromIssuerLocation<JwtDecoder>(issuer) as NimbusJwtDecoder).apply { setJwtValidator(validator(issuer, audience)) }
        }
    }

    /** The checks every token passes: signature (by the decoder), issuer, lifetime, audience. */
    fun validator(
        issuer: String,
        audience: String,
    ): OAuth2TokenValidator<Jwt> =
        DelegatingOAuth2TokenValidator(
            JwtValidators.createDefaultWithIssuer(issuer),
            OAuth2TokenValidator { jwt ->
                if (audience in jwt.audience.orEmpty()) {
                    OAuth2TokenValidatorResult.success()
                } else {
                    OAuth2TokenValidatorResult.failure(OAuth2Error("invalid_token", "the token is not for this API", null))
                }
            },
        )
}

@Configuration(proxyBeanMethods = false)
class SecurityConfiguration(
    private val tokens: TokenRules,
    private val problems: SecurityProblems,
) {
    @Bean
    fun jwtDecoder(
        @Value("\${identity.issuer-uri:}") issuer: String,
        @Value("\${identity.audience:escrow-api}") audience: String,
    ): JwtDecoder = Tokens.decoder(issuer, audience)

    /** Routes with their own authentication (device requests are signed per request), health probes and API docs. */
    @Bean
    @Order(1)
    fun openRoutes(http: HttpSecurity): SecurityFilterChain =
        http
            .securityMatcher(
                "/device/**",
                // Telegram's updates: authenticated by the webhook secret header (notify/TelegramBot.kt).
                "/telegram/webhook",
                "/actuator/health",
                "/actuator/health/**",
                "/actuator/info",
                "/error",
                // API docs: only served where switched on (local and staging); a 404 everywhere else.
                "/docs/openapi/**",
                "/swagger-ui.html",
                "/swagger-ui/**",
                "/v3/api-docs/swagger-config",
            ).authorizeHttpRequests { it.anyRequest().permitAll() }
            .csrf { it.disable() }
            .sessionManagement { it.sessionCreationPolicy(SessionCreationPolicy.STATELESS) }
            .requestCache { it.disable() }
            .build()

    /** core-api and admin-api: a bearer token on every request, no sessions, no cookies (so no CSRF). */
    @Bean
    @Order(2)
    fun apiRoutes(http: HttpSecurity): SecurityFilterChain =
        http
            .securityMatcher("/v1/**", "/admin/v1/**")
            .authorizeHttpRequests {
                it.requestMatchers("/admin/v1/**").access(tokens.operator)
                it.requestMatchers("/v1/**").access(tokens.customer)
            }.oauth2ResourceServer {
                it.jwt { jwt -> jwt.jwtAuthenticationConverter(converter()) }
                it.authenticationEntryPoint(problems)
                it.accessDeniedHandler(problems)
            }.exceptionHandling {
                it.authenticationEntryPoint(problems)
                it.accessDeniedHandler(problems)
            }.csrf { it.disable() }
            .sessionManagement { it.sessionCreationPolicy(SessionCreationPolicy.STATELESS) }
            .requestCache { it.disable() }
            .build()

    /** Anything else does not exist for callers. */
    @Bean
    @Order(3)
    fun everythingElse(http: HttpSecurity): SecurityFilterChain =
        http
            .authorizeHttpRequests { it.anyRequest().denyAll() }
            .exceptionHandling {
                it.authenticationEntryPoint(problems)
                it.accessDeniedHandler(problems)
            }.csrf { it.disable() }
            .sessionManagement { it.sessionCreationPolicy(SessionCreationPolicy.STATELESS) }
            .requestCache { it.disable() }
            .build()

    private fun converter() =
        JwtAuthenticationConverter().apply {
            setPrincipalClaimName("sub")
            setJwtGrantedAuthoritiesConverter { jwt -> tokens.roles(jwt).map { SimpleGrantedAuthority(it.authority) } }
        }
}

/** Refusals as RFC 9457 problems, with the `WWW-Authenticate` challenges of RFC 6750 and RFC 9470. */
@Component
class SecurityProblems(
    private val json: JsonMapper,
) : AuthenticationEntryPoint,
    AccessDeniedHandler {
    override fun commence(
        request: HttpServletRequest,
        response: HttpServletResponse,
        authException: AuthenticationException,
    ) {
        val withToken = request.getHeader("Authorization")?.startsWith("Bearer ", ignoreCase = true) == true
        response.setHeader("WWW-Authenticate", if (withToken) "Bearer error=\"invalid_token\"" else "Bearer")
        write(response, 401, "unauthenticated", "A valid access token is required.")
    }

    override fun handle(
        request: HttpServletRequest,
        response: HttpServletResponse,
        accessDeniedException: org.springframework.security.access.AccessDeniedException,
    ) {
        if ((accessDeniedException as? AuthorizationDeniedException)?.authorizationResult === TokenRules.MfaRequired) {
            response.setHeader(
                "WWW-Authenticate",
                "Bearer error=\"insufficient_user_authentication\", error_description=\"A second factor is required.\"",
            )
            return write(response, 401, "mfa-required", "Sign in again with your second factor.")
        }
        write(response, 403, "forbidden", "This token does not allow this request.")
    }

    private fun write(
        response: HttpServletResponse,
        status: Int,
        type: String,
        detail: String,
    ) {
        response.status = status
        response.contentType = "application/problem+json"
        response.outputStream.write(
            json.writeValueAsBytes(
                mapOf("type" to "urn:escrow:problem:$type", "title" to type.replace('-', ' '), "status" to status, "detail" to detail),
            ),
        )
    }
}

@Configuration(proxyBeanMethods = false)
class IdentityWebConfiguration(
    private val currentUser: CurrentUserResolver,
) : WebMvcConfigurer {
    override fun addArgumentResolvers(resolvers: MutableList<HandlerMethodArgumentResolver>) {
        resolvers.add(currentUser)
    }
}
