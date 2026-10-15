package et.escrow.api

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.beans.factory.annotation.Value
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator
import org.springframework.security.oauth2.core.OAuth2Error
import org.springframework.security.oauth2.core.OAuth2TokenValidator
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.oauth2.jwt.JwtException
import org.springframework.security.oauth2.jwt.JwtValidators
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder
import org.springframework.security.oauth2.jwt.SupplierJwtDecoder
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter
import org.springframework.web.util.UrlPathHelper
import tools.jackson.databind.json.JsonMapper

private fun routed(request: HttpServletRequest): String = UrlPathHelper.defaultInstance.getPathWithinApplication(request)

/**
 * What this deployable serves (IMPLEMENTATION_PLAN §3): `api` (core-api, `/v1`) and `admin-api` (`/admin/v1`), from
 * `app.roles`. The same jar runs as either, so operator routes simply do not exist on the customer deployable, and the
 * other way round. Everything else (device routes, health) is served by both.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class DeployableRoutes(
    private val json: JsonMapper,
    @Value("\${app.roles:api,admin-api}") roles: String,
) : OncePerRequestFilter() {
    private val roles =
        roles
            .split(',')
            .map(String::trim)
            .filter(String::isNotEmpty)
            .toSet()

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        chain: FilterChain,
    ) {
        val path = routed(request)
        val served =
            when {
                path.startsWith("/admin/v1/") -> "admin-api" in roles
                path.startsWith("/v1/") -> "api" in roles
                else -> true
            }
        if (!served) return writeProblem(json, response, 404, "not-found", "Not served here.")
        chain.doFilter(request, response)
    }
}

/** Verifies Cloudflare Access application tokens (`Cf-Access-Jwt-Assertion`). */
fun interface AccessAssertions {
    /** True when [assertion] is a valid Access token for our application. */
    fun valid(assertion: String): Boolean
}

/**
 * Cloudflare Access, from configuration: tokens signed by the team's keys, issued by the team, for the application's
 * audience tag. Without a team domain and audience, nothing is valid.
 */
@Component
class CloudflareAccessAssertions(
    @Value("\${admin.cloudflare-access.team-domain:}") teamDomain: String,
    @Value("\${admin.cloudflare-access.audience:}") audience: String,
) : AccessAssertions {
    private val decoder: JwtDecoder? =
        if (teamDomain.isBlank() || audience.isBlank()) {
            null
        } else {
            SupplierJwtDecoder {
                NimbusJwtDecoder.withJwkSetUri("https://$teamDomain/cdn-cgi/access/certs").build().apply {
                    setJwtValidator(validator("https://$teamDomain", audience))
                }
            }
        }

    override fun valid(assertion: String): Boolean {
        val decoder = decoder ?: return false
        return try {
            decoder.decode(assertion)
            true
        } catch (e: JwtException) {
            false
        }
    }

    companion object {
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
                        OAuth2TokenValidatorResult.failure(OAuth2Error("invalid_token", "not for this Access application", null))
                    }
                },
            )
    }
}

/**
 * admin-api is reachable only through Cloudflare Access (IMPLEMENTATION_PLAN §7): every `/admin/v1` request carries a
 * valid Access token, checked before the operator's own token. `admin.cloudflare-access.required=false` turns this off
 * for local development only; a deployment without Access configured refuses every admin request.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
class CloudflareAccessFilter(
    private val json: JsonMapper,
    private val access: AccessAssertions,
    @Value("\${admin.cloudflare-access.required:true}") private val required: Boolean,
) : OncePerRequestFilter() {
    override fun shouldNotFilter(request: HttpServletRequest) = !required || !routed(request).startsWith("/admin/v1/")

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        chain: FilterChain,
    ) {
        val assertion = request.getHeader(HEADER)
        if (assertion.isNullOrBlank() || !access.valid(assertion)) {
            return writeProblem(json, response, 403, "access-required", "Operator routes are reached only through Cloudflare Access.")
        }
        chain.doFilter(request, response)
    }

    companion object {
        const val HEADER = "Cf-Access-Jwt-Assertion"
    }
}
