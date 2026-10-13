package et.escrow.payments

import et.escrow.ops.SystemFlag
import et.escrow.ops.SystemFlags
import et.escrow.shared.Money
import io.github.resilience4j.circuitbreaker.CircuitBreaker
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig
import io.github.resilience4j.ratelimiter.RateLimiter
import io.github.resilience4j.ratelimiter.RateLimiterConfig
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.web.client.RestClient
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.http.HttpClient
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * HTTP client for the Verify.ET API (https://verify.et/docs/api): `POST /api/verify` and `GET /api/verify/{requestId}`.
 *
 * Every call goes through a rate limiter and a circuit breaker, with connect and read timeouts. Responses are mapped
 * per VERIFY_ET_PLAN §3.3, and nothing but a well-formed 200 with `verified: true` becomes [VerificationOutcome.Verified].
 * The API key is sent as `x-api-key` and appears nowhere else: not in logs, messages or [toString].
 */
class VerifyEtClient(
    baseUrl: String,
    private val apiKey: String,
    private val wait: Duration,
    connectTimeout: Duration,
    readTimeout: Duration,
    private val breaker: CircuitBreaker,
    private val limiter: RateLimiter,
) {
    init {
        require(apiKey.isNotBlank()) { "a Verify.ET API key is required" }
    }

    private val json = JsonMapper.builder().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build()

    private val http =
        RestClient
            .builder()
            .baseUrl(baseUrl)
            .requestFactory(
                JdkClientHttpRequestFactory(
                    HttpClient.newBuilder().connectTimeout(connectTimeout).build(),
                ).apply { setReadTimeout(readTimeout) },
            ).build()

    /** `POST /api/verify?waitMs=…` with the claim ID as `Idempotency-Key`. */
    fun verify(request: VerificationRequest): VerificationOutcome =
        guarded {
            http
                .post()
                .uri { it.path("/api/verify").queryParam("waitMs", wait.toMillis()).build() }
                .header(API_KEY, apiKey)
                .header(IDEMPOTENCY_KEY, request.claimId.toString())
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .body(json.writeValueAsString(mapOf("bank" to request.provider, "transactionNumber" to request.reference)))
                .exchange { _, response -> Response(response.statusCode.value(), response.headers, response.body.readAllBytes()) }
        }.let { it.fold(onAnswer = { answer -> interpretVerify(request, answer) }) }

    /**
     * `GET /api/verify/{requestId}`. While queued or running, the request stays [VerificationOutcome.Queued]. Once
     * completed, the receipt is taken from the status response when it carries one, otherwise fetched by repeating the
     * original request with the same idempotency key.
     */
    fun status(
        request: VerificationRequest,
        requestId: String,
    ): VerificationOutcome =
        guarded {
            http
                .get()
                .uri("/api/verify/{id}", requestId)
                .header(API_KEY, apiKey)
                .accept(MediaType.APPLICATION_JSON)
                .exchange { _, response -> Response(response.statusCode.value(), response.headers, response.body.readAllBytes()) }
        }.let { it.fold(onAnswer = { answer -> interpretStatus(request, requestId, answer) }, requestId = requestId) }

    override fun toString() = "VerifyEtClient(breaker=${breaker.state})"

    private fun interpretVerify(
        request: VerificationRequest,
        answer: Response,
    ): VerificationOutcome =
        when (answer.status) {
            200 -> parsed(answer) { root -> completed(request, root) }
            202 ->
                parsed(answer) { root ->
                    val requestId =
                        root.text("requestId") ?: root.path("verification").text("requestId")
                            ?: return@parsed unreadable("queued without a requestId")
                    VerificationOutcome.Queued(requestId, root.path("links").long("pollAfterMs")?.let(Duration::ofMillis))
                }
            else -> failure(answer)
        }

    private fun interpretStatus(
        request: VerificationRequest,
        requestId: String,
        answer: Response,
    ): VerificationOutcome {
        if (answer.status != 200) return failure(answer, requestId)
        return parsed(answer) { root ->
            val data = root.path("data").let { if (it.isArray) it.path(0) else it }
            when (data.text("processingStatus") ?: root.path("verification").text("processingStatus")) {
                "queued", "running", null -> VerificationOutcome.Queued(requestId, null)
                "completed" ->
                    when {
                        data.bool("verified") != true -> VerificationOutcome.NotVerified(data.text("status") ?: "not verified")
                        data.has("amount") -> evidence(request, data)
                        else -> verify(request)
                    }
                else -> VerificationOutcome.NotVerified(data.text("status") ?: data.text("processingStatus") ?: "failed")
            }
        }
    }

    /** A completed `POST /api/verify` (200). */
    private fun completed(
        request: VerificationRequest,
        root: JsonNode,
    ): VerificationOutcome {
        val verification = root.path("verification")
        val receipts =
            root
                .path("data")
                .takeIf { it.isArray }
                ?.toList()
                .orEmpty()
        val verified = verification.bool("verified") ?: receipts.any { it.bool("verified") == true }
        if (!verified) {
            return VerificationOutcome.NotVerified(verification.text("status") ?: receipts.firstOrNull()?.text("status") ?: "not verified")
        }
        val receipt = receipts.firstOrNull { it.bool("verified") != false } ?: return unreadable("verified without a receipt")
        return evidence(request, receipt)
    }

    private fun evidence(
        request: VerificationRequest,
        receipt: JsonNode,
    ): VerificationOutcome {
        val reference = receipt.text("referenceNumber") ?: receipt.text("receiptNumber")
        if (reference != null && !reference.equals(request.reference, ignoreCase = true)) {
            return VerificationOutcome.NotVerified("the receipt is for a different reference")
        }
        val currency = receipt.text("currency")
        if (currency != null && currency != "ETB") return VerificationOutcome.NotVerified("the receipt is in $currency, not ETB")
        val amount =
            receipt.path("amount").takeIf { it.isNumber || it.isString }?.let { amountOf(it) }
                ?: return unreadable("receipt without a readable amount")
        val time =
            receipt.text("timestamp")?.let { runCatching { Instant.parse(it) }.getOrNull() }
                ?: return unreadable("receipt without a readable time")
        val history = receipt.path("confirmationHistory")
        val match = receipt.path("settlementAccountMatch")
        val kept = json.createObjectNode()
        for (field in RECEIPT_FIELDS) receipt.get(field)?.let { kept.replace(field, it) }
        return VerificationOutcome.Verified(
            ReferenceEvidence(
                provider = request.provider,
                reference = request.reference,
                amount = amount,
                receiverAccount = receipt.text("receiverAccount"),
                receiverName = receipt.text("receiverName"),
                senderName = receipt.text("senderName"),
                transactionTime = time,
                firstConfirmation = history.bool("isFirstConfirmation"),
                settlementMatch = match.bool("matched")?.let { SettlementMatch(it, match.bool("ambiguous") ?: false) },
                rawRedacted = json.writeValueAsString(kept),
            ),
        )
    }

    /** Exact: the JSON number's decimal digits become centimes; more than two decimals is unreadable, never rounded. */
    private fun amountOf(node: JsonNode): Money? =
        runCatching {
            val text = if (node.isNumber) node.decimalValue().stripTrailingZeros().toPlainString() else node.asString()
            Money.parse(text).takeIf { it.isPositive }
        }.getOrNull()

    private fun failure(
        answer: Response,
        requestId: String? = null,
    ): VerificationOutcome.Unavailable =
        when (answer.status) {
            402 -> VerificationOutcome.Unavailable("Verify.ET credits are used up", Severity.OPS_ALERT, requestId = requestId)
            429, 503 ->
                VerificationOutcome.Unavailable(
                    "Verify.ET is busy (${answer.status})",
                    Severity.TRANSIENT,
                    retryAfter(answer),
                    requestId,
                )
            401, 403 ->
                VerificationOutcome.Unavailable(
                    "Verify.ET refused the API key (${answer.status})",
                    Severity.CRITICAL,
                    requestId = requestId,
                )
            409 ->
                VerificationOutcome.Unavailable(
                    "idempotency key reused for a different request",
                    Severity.CRITICAL,
                    requestId = requestId,
                )
            422 -> VerificationOutcome.Unavailable("Verify.ET rejected the request as invalid", Severity.CRITICAL, requestId = requestId)
            in 500..599 ->
                VerificationOutcome.Unavailable(
                    "Verify.ET error ${answer.status}",
                    Severity.TRANSIENT,
                    retryAfter(answer),
                    requestId,
                )
            else ->
                VerificationOutcome.Unavailable(
                    "unexpected Verify.ET status ${answer.status}",
                    Severity.CRITICAL,
                    requestId = requestId,
                )
        }

    private fun retryAfter(answer: Response): Duration? =
        answer.headers
            .getFirst(HttpHeaders.RETRY_AFTER)
            ?.toLongOrNull()
            ?.let(Duration::ofSeconds)

    private inline fun parsed(
        answer: Response,
        read: (JsonNode) -> VerificationOutcome,
    ): VerificationOutcome {
        val root =
            runCatching { json.readTree(answer.body) }.getOrNull()?.takeIf { it.isObject }
                ?: return unreadable("response is not a JSON object")
        return runCatching { read(root) }.getOrElse { unreadable("response could not be read") }
    }

    private fun unreadable(reason: String) = VerificationOutcome.Unavailable("unreadable Verify.ET response: $reason", Severity.CRITICAL)

    /** Rate limiter, then circuit breaker, then the call. Server errors and I/O failures count against the breaker. */
    private fun guarded(call: () -> Response): Attempt {
        if (!limiter.acquirePermission()) {
            return Attempt.Refused(
                VerificationOutcome.Unavailable("Verify.ET rate limit reached", Severity.TRANSIENT, Duration.ofSeconds(1)),
            )
        }
        if (!breaker.tryAcquirePermission()) {
            return Attempt.Refused(
                VerificationOutcome.Unavailable("Verify.ET circuit is open", Severity.TRANSIENT),
            )
        }
        val start = System.nanoTime()
        return try {
            val response = call()
            val elapsed = System.nanoTime() - start
            if (response.status >=
                500
            ) {
                breaker.onError(elapsed, TimeUnit.NANOSECONDS, ServerError(response.status))
            } else {
                breaker.onSuccess(elapsed, TimeUnit.NANOSECONDS)
            }
            Attempt.Answered(response)
        } catch (e: Exception) {
            breaker.onError(System.nanoTime() - start, TimeUnit.NANOSECONDS, e)
            log.warn("Verify.ET call failed: {}", e.javaClass.simpleName)
            Attempt.Refused(VerificationOutcome.Unavailable("Verify.ET did not answer (${e.javaClass.simpleName})", Severity.TRANSIENT))
        }
    }

    private class Response(
        val status: Int,
        val headers: HttpHeaders,
        val body: ByteArray,
    )

    private sealed interface Attempt {
        data class Answered(
            val response: Response,
        ) : Attempt

        data class Refused(
            val outcome: VerificationOutcome.Unavailable,
        ) : Attempt

        fun fold(
            onAnswer: (Response) -> VerificationOutcome,
            requestId: String? = null,
        ): VerificationOutcome =
            when (this) {
                is Answered -> onAnswer(response)
                is Refused -> outcome.copy(requestId = requestId)
            }
    }

    private class ServerError(
        status: Int,
    ) : RuntimeException("server error $status")

    private fun JsonNode.text(field: String): String? = get(field)?.takeIf { it.isString }?.asString()?.takeIf { it.isNotBlank() }

    private fun JsonNode.bool(field: String): Boolean? = get(field)?.takeIf { it.isBoolean }?.booleanValue()

    private fun JsonNode.long(field: String): Long? = get(field)?.takeIf { it.isIntegralNumber }?.longValue()

    companion object {
        private const val API_KEY = "x-api-key"
        private const val IDEMPOTENCY_KEY = "Idempotency-Key"
        private val RECEIPT_FIELDS =
            listOf(
                "bank",
                "status",
                "verified",
                "amount",
                "currency",
                "senderName",
                "receiverName",
                "receiverAccount",
                "referenceNumber",
                "receiptNumber",
                "timestamp",
                "confirmationHistory",
                "settlementAccountMatch",
            )
        private val log = LoggerFactory.getLogger(VerifyEtClient::class.java)

        fun breaker(name: String = "verify-et"): CircuitBreaker =
            CircuitBreaker.of(
                name,
                CircuitBreakerConfig
                    .custom()
                    .slidingWindowSize(20)
                    .minimumNumberOfCalls(10)
                    .failureRateThreshold(50f)
                    .waitDurationInOpenState(Duration.ofSeconds(30))
                    .build(),
            )

        fun limiter(
            perSecond: Int,
            name: String = "verify-et",
        ): RateLimiter =
            RateLimiter.of(
                name,
                RateLimiterConfig
                    .custom()
                    .limitForPeriod(perSecond)
                    .limitRefreshPeriod(Duration.ofSeconds(1))
                    .timeoutDuration(Duration.ZERO)
                    .build(),
            )
    }
}

/** [ReferenceVerifier] backed by Verify.ET, behind the `verify_et_enabled` kill switch. */
class VerifyEtVerifier(
    private val client: VerifyEtClient,
    private val enabled: () -> Boolean,
) : ReferenceVerifier {
    override val name = "verify_et"

    override fun supports(provider: String) = provider == "telebirr"

    override fun verify(request: VerificationRequest): VerificationOutcome = whenEnabled(request) { client.verify(request) }

    override fun poll(
        request: VerificationRequest,
        requestId: String,
    ): VerificationOutcome = whenEnabled(request) { client.status(request, requestId) }

    private fun whenEnabled(
        request: VerificationRequest,
        call: () -> VerificationOutcome,
    ): VerificationOutcome {
        if (!supports(
                request.provider,
            )
        ) {
            return VerificationOutcome.Unavailable("Verify.ET is not used for ${request.provider}", Severity.CRITICAL)
        }
        if (!enabled()) return VerificationOutcome.Unavailable("Verify.ET is switched off", Severity.TRANSIENT)
        return call()
    }
}

/**
 * Present only when `VERIFY_ET_API_KEY` is set. The key has no default anywhere; without it there is no verifier and
 * deposit-by-reference claims wait for an operator.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = ["VERIFY_ET_API_KEY"])
class VerifyEtConfiguration {
    @Bean
    fun verifyEtClient(
        @Value("\${VERIFY_ET_API_KEY}") apiKey: String,
        @Value("\${payments.verify-et.base-url:https://verify.et}") baseUrl: String,
        @Value("\${payments.verify-et.wait:PT8S}") wait: Duration,
        @Value("\${payments.verify-et.connect-timeout:PT3S}") connectTimeout: Duration,
        @Value("\${payments.verify-et.rate-per-second:5}") perSecond: Int,
    ) = VerifyEtClient(
        baseUrl,
        apiKey,
        wait,
        connectTimeout,
        wait.plusSeconds(5),
        VerifyEtClient.breaker(),
        VerifyEtClient.limiter(perSecond),
    )

    @Bean
    fun verifyEtVerifier(
        client: VerifyEtClient,
        flags: SystemFlags,
    ) = VerifyEtVerifier(client) { flags.isOn(SystemFlag.VERIFY_ET_ENABLED) }
}
