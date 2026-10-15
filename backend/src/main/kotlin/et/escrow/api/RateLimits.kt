package et.escrow.api

import io.github.resilience4j.ratelimiter.RateLimiterConfig
import io.github.resilience4j.ratelimiter.RateLimiterRegistry
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.beans.factory.annotation.Value
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter
import org.springframework.web.util.UrlPathHelper
import tools.jackson.databind.json.JsonMapper
import java.time.Duration

/** Fixed-window limiters, one per key, created on first use. */
class Limiters(
    perMinute: Int,
) {
    private val registry =
        RateLimiterRegistry.of(
            RateLimiterConfig
                .custom()
                .limitForPeriod(perMinute)
                .limitRefreshPeriod(Duration.ofMinutes(1))
                .timeoutDuration(Duration.ZERO)
                .build(),
        )

    fun allow(key: String): Boolean = registry.rateLimiter(key).acquirePermission()
}

private fun isApi(request: HttpServletRequest): Boolean {
    val path = UrlPathHelper.defaultInstance.getPathWithinApplication(request)
    return path.startsWith("/v1/") || path.startsWith("/admin/v1/")
}

/** Refused until the minute window resets: at most 60 seconds. */
private fun refuse(
    json: JsonMapper,
    response: HttpServletResponse,
    detail: String,
) {
    response.setHeader("Retry-After", "60")
    writeProblem(json, response, 429, "rate-limited", detail)
}

/**
 * Per-address limit on core-api and admin-api, before authentication: token guessing and floods from one address are
 * cut off before any token is checked. The address is the client's as the trusted reverse proxy reports it
 * (`server.forward-headers-strategy`).
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
class AddressRateLimitFilter(
    private val json: JsonMapper,
    @Value("\${api.rate-limits.per-address-per-minute:300}") perMinute: Int,
) : OncePerRequestFilter() {
    private val limiters = Limiters(perMinute)

    override fun shouldNotFilter(request: HttpServletRequest) = !isApi(request)

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        chain: FilterChain,
    ) {
        val key = request.remoteAddr ?: "unknown"
        if (!limiters.allow(key)) return refuse(json, response, "Too many requests from this address.")
        chain.doFilter(request, response)
    }
}

/** Per-user limit on core-api and admin-api, after authentication: one account cannot flood the API from many addresses. */
@Component
class UserRateLimitFilter(
    private val json: JsonMapper,
    @Value("\${api.rate-limits.per-user-per-minute:120}") perMinute: Int,
) : OncePerRequestFilter() {
    private val limiters = Limiters(perMinute)

    override fun shouldNotFilter(request: HttpServletRequest) = !isApi(request)

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        chain: FilterChain,
    ) {
        val key = request.userPrincipal?.name ?: return chain.doFilter(request, response)
        if (!limiters.allow(key)) return refuse(json, response, "Too many requests from this account.")
        chain.doFilter(request, response)
    }
}
