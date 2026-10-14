package et.escrow.api

import et.escrow.devices.AttestationOutcome
import et.escrow.devices.CommandAck
import et.escrow.devices.CommandReply
import et.escrow.devices.CommandResultStatus
import et.escrow.devices.Device
import et.escrow.devices.DeviceAuthentication
import et.escrow.devices.DeviceGateway
import et.escrow.devices.DeviceRequests
import et.escrow.devices.DeviceStatus
import et.escrow.devices.Devices
import et.escrow.devices.MenuScripts
import et.escrow.devices.RequestFailure
import et.escrow.devices.SignedDeviceRequest
import et.escrow.payments.DeviceSmsReport
import et.escrow.payments.InboxStatus
import et.escrow.payments.TelebirrDeviceEvents
import et.escrow.payments.TelebirrSmsKind
import et.escrow.recon.BalanceSource
import et.escrow.recon.InvalidObservationException
import et.escrow.recon.WalletReconciliation
import et.escrow.shared.Money
import io.github.resilience4j.ratelimiter.RateLimiter
import io.github.resilience4j.ratelimiter.RateLimiterConfig
import io.github.resilience4j.ratelimiter.RateLimiterRegistry
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Component
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.filter.OncePerRequestFilter
import org.springframework.web.util.UrlPathHelper
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID

/**
 * Authenticates every `/device/v1` request except the two enrolment calls (DEVICE_API.md, "Signed requests"), and
 * limits each device's request rate. An authenticated request carries its [Device] as the [DEVICE] attribute.
 * Unauthenticated enrolment calls share one global limit. Device routes are outside the idempotency filter's `/v1/`
 * prefix: devices make their requests idempotent themselves (dedupe keys, single-use command ids).
 */
@Component
class DeviceAuthFilter(
    private val requests: DeviceRequests,
    private val json: JsonMapper,
    @Value("\${devices.requests.per-device-per-minute:120}") perDevice: Int,
    @Value("\${devices.requests.enrolment-per-minute:20}") enrolment: Int,
    @param:Value("\${devices.requests.max-body:64KB}") private val maxBody: org.springframework.util.unit.DataSize,
) : OncePerRequestFilter() {
    private val perDeviceLimits = RateLimiterRegistry.of(limit(perDevice))
    private val enrolmentLimit = RateLimiter.of("device-enrolment", limit(enrolment))

    // Decided on the path Spring routes on (decoded, `;params` removed, `//` collapsed), never the raw URI: otherwise
    // `//device/v1/...` or `/device/v1/%65vents/...` could reach a controller without passing through here.
    override fun shouldNotFilter(request: HttpServletRequest) = !routed(request).startsWith(PREFIX)

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        chain: FilterChain,
    ) {
        val body = request.inputStream.readNBytes(maxBody.toBytes().toInt() + 1)
        if (body.size > maxBody.toBytes()) return writeProblem(json, response, 413, "request-too-large", "The request body is too large.")
        val cached = CachedBodyRequest(request, body)
        if (routed(request) in UNSIGNED) {
            if (!enrolmentLimit.acquirePermission()) {
                return writeProblem(
                    json,
                    response,
                    429,
                    "rate-limited",
                    "Too many enrolment requests.",
                )
            }
            return chain.doFilter(cached, response)
        }
        val signed =
            SignedDeviceRequest(
                method = request.method,
                pathAndQuery = request.requestURI + (request.queryString?.let { "?$it" } ?: ""),
                deviceId = request.getHeader("X-Device-Id"),
                timestamp = request.getHeader("X-Device-Timestamp"),
                nonce = request.getHeader("X-Device-Nonce"),
                signature = request.getHeader("X-Device-Signature"),
                body = body,
            )
        when (val auth = requests.authenticate(signed)) {
            is DeviceAuthentication.Refused -> {
                log.warn("device request refused: {} {} ({})", request.method, request.requestURI, auth.reason)
                writeProblem(json, response, 401, "request-signature", "The request signature was refused.")
            }
            is DeviceAuthentication.Authenticated -> {
                if (!perDeviceLimits.rateLimiter(auth.device.id.toString()).acquirePermission()) {
                    return writeProblem(json, response, 429, "rate-limited", "Too many requests from this device.")
                }
                cached.setAttribute(DEVICE, auth.device)
                chain.doFilter(cached, response)
            }
        }
    }

    private fun routed(request: HttpServletRequest): String = UrlPathHelper.defaultInstance.getPathWithinApplication(request)

    private fun limit(perMinute: Int) =
        RateLimiterConfig
            .custom()
            .limitForPeriod(perMinute)
            .limitRefreshPeriod(Duration.ofMinutes(1))
            .timeoutDuration(Duration.ZERO)
            .build()

    companion object {
        const val PREFIX = "/device/v1/"
        const val DEVICE = "et.escrow.device"
        val UNSIGNED = setOf("/device/v1/enrolment/challenge", "/device/v1/enrolment")
        private val log = LoggerFactory.getLogger(DeviceAuthFilter::class.java)
    }
}

data class EnrolmentRequest(
    val challengeId: UUID,
    val chain: List<String>,
    val label: String,
    val enrolmentCode: String,
)

data class AttestationRequest(
    val challengeId: UUID,
    val chain: List<String>,
    val nonceSignature: String,
)

data class IntegrityFailedRequest(
    val reason: String,
)

data class SmsEventRequest(
    val dedupeKey: String,
    val sender: String,
    val receivedAt: Instant,
    val body: String,
    val timeSuspect: Boolean = false,
    val source: String = "BROADCAST",
)

data class BalanceEventRequest(
    val balance: String,
    val observedAt: Instant,
    val source: String,
)

data class CommandAckRequest(
    val state: String,
)

data class CommandResultRequest(
    val status: String,
    val reason: String? = null,
    val evidence: Map<String, Any?> = emptyMap(),
)

/** The device API (DEVICE_API.md): enrolment, attestation, commands, menu scripts and events. */
@RestController
@RequestMapping("/device/v1")
class DeviceApiController(
    private val devices: Devices,
    private val events: TelebirrDeviceEvents,
    private val reconciliation: WalletReconciliation,
    private val gateway: DeviceGateway,
    private val menuScripts: MenuScripts,
    @param:Value("\${devices.commands.poll-wait:PT30S}") private val pollWait: Duration,
) {
    @PostMapping("/enrolment/challenge")
    fun enrolmentChallenge(): ResponseEntity<Any> = challenge(devices.enrolmentChallenge())

    @PostMapping("/enrolment")
    fun enrol(
        @RequestBody body: EnrolmentRequest,
    ): ResponseEntity<Any> {
        val chain = decodeChain(body.chain) ?: return problem(HttpStatus.BAD_REQUEST, "malformed", "The chain is not base64url.")
        return when (val outcome = devices.enrol(body.challengeId, chain, body.label, body.enrolmentCode)) {
            is AttestationOutcome.Passed ->
                ResponseEntity.status(HttpStatus.CREATED).body(
                    mapOf("deviceId" to outcome.deviceId, "ticket" to outcome.ticket.token, "ticketExpiresAt" to outcome.ticket.expiresAt),
                )
            else -> refusal(outcome)
        }
    }

    @PostMapping("/attestation/challenge")
    fun attestationChallenge(request: HttpServletRequest): ResponseEntity<Any> = challenge(devices.attestationChallenge(device(request).id))

    @PostMapping("/attestation")
    fun attest(
        request: HttpServletRequest,
        @RequestBody body: AttestationRequest,
    ): ResponseEntity<Any> {
        val chain = decodeChain(body.chain) ?: return problem(HttpStatus.BAD_REQUEST, "malformed", "The chain is not base64url.")
        val signature =
            decode(body.nonceSignature) ?: return problem(HttpStatus.BAD_REQUEST, "malformed", "The signature is not base64url.")
        return when (val outcome = devices.attest(device(request).id, body.challengeId, chain, signature)) {
            is AttestationOutcome.Passed ->
                ResponseEntity.ok(
                    mapOf(
                        "ticket" to outcome.ticket.token,
                        "ticketExpiresAt" to outcome.ticket.expiresAt,
                    ),
                )
            else -> refusal(outcome)
        }
    }

    /** The long poll for the next command: 200 with its signed envelope, or 204 after [pollWait]. Needs a ticket. */
    @GetMapping("/commands/next")
    fun nextCommand(request: HttpServletRequest): ResponseEntity<Any> {
        val device = ticketed(request) ?: return ticketRequired()
        val command = gateway.next(device.id, pollWait) ?: return ResponseEntity.noContent().build()
        return ResponseEntity.ok(mapOf("command" to encode(command.command), "signature" to encode(command.signature)))
    }

    /**
     * The device's progress on a command. Needs a ticket: the app dials only after STARTED is accepted, so no payout
     * starts on a device whose integrity is not currently vouched for.
     */
    @PostMapping("/commands/{id}/ack")
    fun ackCommand(
        request: HttpServletRequest,
        @PathVariable id: String,
        @RequestBody body: CommandAckRequest,
    ): ResponseEntity<Any> {
        val device = ticketed(request) ?: return ticketRequired()
        val commandId = uuid(id) ?: return unknownCommand()
        val ack =
            runCatching { CommandAck.valueOf(body.state) }.getOrNull()
                ?: return problem(HttpStatus.BAD_REQUEST, "malformed", "The state is VERIFIED, STARTED or USSD_DONE.")
        return reply(gateway.ack(device.id, commandId, ack))
    }

    /**
     * How a command ended. Signed, no ticket needed: a result must reach us even from a device whose ticket lapsed or
     * that was quarantined since. What it is worth is decided by [DeviceGateway], not here.
     */
    @PostMapping("/commands/{id}/result")
    fun commandResult(
        request: HttpServletRequest,
        @PathVariable id: String,
        @RequestBody body: CommandResultRequest,
    ): ResponseEntity<Any> {
        val device = device(request)
        val commandId = uuid(id) ?: return unknownCommand()
        val status =
            runCatching { CommandResultStatus.valueOf(body.status) }.getOrNull()
                ?: return problem(HttpStatus.BAD_REQUEST, "malformed", "The status is SUCCEEDED, FAILED, UNKNOWN or REJECTED.")
        val evidence =
            body.evidence
                .filterKeys { it in EVIDENCE }
                .mapNotNull { (key, value) -> (value as? String)?.let { key to it.take(MAX_EVIDENCE) } }
                .toMap()
        return reply(gateway.report(device.id, commandId, status, body.reason?.take(MAX_REASON), evidence))
    }

    /** The current menu script, signed by the command key. Needs a ticket. */
    @GetMapping("/menu-script")
    fun menuScript(request: HttpServletRequest): ResponseEntity<Any> {
        ticketed(request) ?: return ticketRequired()
        val script =
            menuScripts.current
                ?: return problem(HttpStatus.SERVICE_UNAVAILABLE, "menu-script-unavailable", "No signed menu script is available.")
        return ResponseEntity.ok(mapOf("script" to encode(script.bytes), "signature" to encode(script.signature)))
    }

    @PostMapping("/events/integrity-failed")
    fun integrityFailed(
        request: HttpServletRequest,
        @RequestBody body: IntegrityFailedRequest,
    ): ResponseEntity<Any> {
        val device = device(request)
        devices.quarantine(device.id, "the device reported an integrity failure: ${body.reason.take(MAX_REASON)}", "device:${device.id}")
        return ResponseEntity.noContent().build()
    }

    /**
     * A Telebirr SMS the device received. Stored once per transaction for the deposit matcher; the backend re-parses
     * the body itself and never uses the device's parse. Its wallet balance is also a balance reading for
     * reconciliation, unless the SMS is dated implausibly.
     */
    @PostMapping("/events/sms")
    fun sms(
        request: HttpServletRequest,
        @RequestBody body: SmsEventRequest,
    ): ResponseEntity<Any> {
        val device = activeDevice(request) ?: return quarantined()
        val receipt =
            events.receiveSms(
                DeviceSmsReport(device.id, body.dedupeKey, body.sender, body.receivedAt, body.body, body.timeSuspect, body.source),
            )
        // A new debit SMS may be the evidence a payout waits for: settle it before reading the balance it states.
        if (receipt.kind == TelebirrSmsKind.DEBIT && receipt.status == InboxStatus.ACCEPTED.name) gateway.debitReceived(device.id)
        receipt.walletBalance?.let { (balance, at) -> observe(device, balance, at, BalanceSource.DEVICE_SMS) }
        return ResponseEntity.accepted().body(mapOf("status" to receipt.status))
    }

    /** A wallet balance the device read (a `*127#` balance check, or the balance line of an SMS). */
    @PostMapping("/events/balance")
    fun balance(
        request: HttpServletRequest,
        @RequestBody body: BalanceEventRequest,
    ): ResponseEntity<Any> {
        val device = activeDevice(request) ?: return quarantined()
        val balance =
            runCatching { Money.parse(body.balance) }.getOrNull() ?: return problem(HttpStatus.BAD_REQUEST, "malformed", "Bad balance.")
        val source =
            when (body.source) {
                "USSD" -> BalanceSource.DEVICE_USSD
                "SMS" -> BalanceSource.DEVICE_SMS
                else -> return problem(HttpStatus.BAD_REQUEST, "malformed", "The source is USSD or SMS.")
            }
        if (reconciliation.wallets.isEmpty()) return problem(HttpStatus.CONFLICT, "no-wallet", "No wallet is configured.")
        return try {
            val result = reconciliation.record(reconciliation.wallets.single(), balance, body.observedAt, source, "device:${device.id}")
            ResponseEntity.ok(mapOf("status" to result.status.name))
        } catch (e: InvalidObservationException) {
            problem(HttpStatus.UNPROCESSABLE_CONTENT, "observation-refused", e.message ?: "refused")
        }
    }

    private fun observe(
        device: Device,
        balance: Money,
        at: Instant,
        source: BalanceSource,
    ) {
        val wallet = reconciliation.wallets.singleOrNull() ?: return
        try {
            reconciliation.record(wallet, balance, at, source, "device:${device.id}")
        } catch (e: InvalidObservationException) {
            // An old SMS from an inbox re-scan says nothing about the balance now.
            log.debug("SMS balance not used for reconciliation: {}", e.message)
        }
    }

    /** The authenticated device. A request that somehow reached here without one is refused, never served. */
    private fun device(request: HttpServletRequest) =
        request.getAttribute(DeviceAuthFilter.DEVICE) as? Device ?: throw UnauthenticatedDevice()

    private class UnauthenticatedDevice : RuntimeException()

    @ExceptionHandler(UnauthenticatedDevice::class)
    fun unauthenticated(): ResponseEntity<Any> = problem(HttpStatus.UNAUTHORIZED, "request-signature", "The request signature was refused.")

    /** The authenticated device, if the request also carries one of its current integrity tickets. */
    private fun ticketed(request: HttpServletRequest): Device? {
        val device = device(request)
        val token =
            request
                .getHeader("Authorization")
                ?.takeIf { it.startsWith(TICKET) }
                ?.removePrefix(TICKET)
                ?.trim() ?: return null
        return device.takeIf { token.isNotEmpty() && devices.validTicket(it.id, token) }
    }

    private fun ticketRequired() = problem(HttpStatus.UNAUTHORIZED, "ticket-required", "A current integrity ticket is required.")

    private fun unknownCommand() = problem(HttpStatus.NOT_FOUND, "unknown-command", "No such command for this device.")

    private fun reply(reply: CommandReply): ResponseEntity<Any> =
        when (reply) {
            CommandReply.Accepted -> ResponseEntity.noContent().build()
            CommandReply.NotFound -> unknownCommand()
            is CommandReply.Refused -> problem(HttpStatus.CONFLICT, "command-state", reply.reason)
        }

    private fun uuid(text: String) = runCatching { UUID.fromString(text) }.getOrNull()

    /** Events from a quarantined device are refused: it may be compromised. */
    private fun activeDevice(request: HttpServletRequest) = device(request).takeIf { it.status == DeviceStatus.ACTIVE }

    private fun quarantined() = problem(HttpStatus.LOCKED, "device-quarantined", "The device is quarantined.")

    private fun challenge(challenge: et.escrow.devices.DeviceChallenge): ResponseEntity<Any> =
        ResponseEntity.ok(mapOf("challengeId" to challenge.id, "nonce" to encode(challenge.nonce), "expiresAt" to challenge.expiresAt))

    private fun refusal(outcome: AttestationOutcome): ResponseEntity<Any> =
        when (outcome) {
            is AttestationOutcome.Failed ->
                problem(HttpStatus.FORBIDDEN, "attestation-failed", "The attestation failed.", mapOf("failure" to outcome.failure.name))
            is AttestationOutcome.StillQuarantined -> quarantined()
            is AttestationOutcome.Refused ->
                when (outcome.failure) {
                    RequestFailure.SIGNATURE_INVALID, RequestFailure.DEVICE_UNKNOWN ->
                        problem(HttpStatus.UNAUTHORIZED, "request-signature", "The request signature was refused.")
                    RequestFailure.ENROLMENT_CODE_INVALID ->
                        problem(HttpStatus.FORBIDDEN, "enrolment-code", "The enrolment code is unknown, expired or already used.")
                    RequestFailure.ALREADY_ENROLLED -> problem(HttpStatus.CONFLICT, "already-enrolled", "This key is already enrolled.")
                    else -> problem(HttpStatus.CONFLICT, "challenge", "The challenge is used, expired or unknown.")
                }
            is AttestationOutcome.Passed -> error("not a refusal")
        }

    private fun problem(
        status: HttpStatus,
        type: String,
        detail: String,
        extra: Map<String, Any> = emptyMap(),
    ): ResponseEntity<Any> =
        ResponseEntity
            .status(status)
            .contentType(MediaType.APPLICATION_PROBLEM_JSON)
            .body(
                mapOf(
                    "type" to "urn:escrow:problem:$type",
                    "title" to type.replace('-', ' '),
                    "status" to status.value(),
                    "detail" to detail,
                ) +
                    extra,
            )

    private fun decodeChain(chain: List<String>): List<ByteArray>? = chain.map { decode(it) ?: return null }

    private fun decode(text: String): ByteArray? = runCatching { Base64.getUrlDecoder().decode(text) }.getOrNull()

    private fun encode(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private companion object {
        const val MAX_REASON = 500
        const val MAX_EVIDENCE = 8_000
        const val TICKET = "Ticket "

        /** What a PAYOUT result may carry (DEVICE_API.md); anything else is dropped. */
        val EVIDENCE = setOf("transcript", "menuScript", "transactionId", "serviceFee", "vat", "smsDedupeKey", "recipientName")
        val log = LoggerFactory.getLogger(DeviceApiController::class.java)
    }
}
