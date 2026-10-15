package et.escrow.api

import et.escrow.api.contract.device.CommandsApi
import et.escrow.api.contract.device.EnrolmentApi
import et.escrow.api.contract.device.EventsApi
import et.escrow.api.contract.device.model.AttestationRequest
import et.escrow.api.contract.device.model.BalanceEventRequest
import et.escrow.api.contract.device.model.BalanceReceipt
import et.escrow.api.contract.device.model.Challenge
import et.escrow.api.contract.device.model.CommandAckRequest
import et.escrow.api.contract.device.model.CommandEnvelope
import et.escrow.api.contract.device.model.CommandResultRequest
import et.escrow.api.contract.device.model.Enrolment
import et.escrow.api.contract.device.model.EnrolmentRequest
import et.escrow.api.contract.device.model.IntegrityFailedRequest
import et.escrow.api.contract.device.model.MenuScript
import et.escrow.api.contract.device.model.SmsEventRequest
import et.escrow.api.contract.device.model.SmsReceipt
import et.escrow.api.contract.device.model.Ticket
import et.escrow.devices.AttestationOutcome
import et.escrow.devices.CommandAck
import et.escrow.devices.CommandReply
import et.escrow.devices.CommandResultStatus
import et.escrow.devices.Device
import et.escrow.devices.DeviceAuthentication
import et.escrow.devices.DeviceChallenge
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
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Component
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

/**
 * The device API (DEVICE_API.md): enrolment, attestation, commands, menu scripts and events. Implements the interfaces
 * generated from `api/openapi/device-api.yaml`, so the routes and payloads cannot drift from the contract. Refusals are
 * thrown as [ApiProblem]s.
 */
@RestController
class DeviceApiController(
    // The current request, through Spring's request-scoped proxy: the device the signature filter authenticated.
    private val request: HttpServletRequest,
    private val devices: Devices,
    private val events: TelebirrDeviceEvents,
    private val reconciliation: WalletReconciliation,
    private val gateway: DeviceGateway,
    private val menuScripts: MenuScripts,
    @param:Value("\${devices.commands.poll-wait:PT30S}") private val pollWait: Duration,
) : EnrolmentApi,
    CommandsApi,
    EventsApi {
    override fun enrolmentChallenge(): ResponseEntity<Challenge> = ResponseEntity.ok(challenge(devices.enrolmentChallenge()))

    override fun enrol(enrolmentRequest: EnrolmentRequest): ResponseEntity<Enrolment> {
        val chain = decodeChain(enrolmentRequest.chain) ?: throw malformed("The chain is not base64url.")
        return when (
            val outcome =
                devices.enrol(enrolmentRequest.challengeId, chain, enrolmentRequest.label, enrolmentRequest.enrolmentCode)
        ) {
            is AttestationOutcome.Passed ->
                ResponseEntity
                    .status(HttpStatus.CREATED)
                    .body(Enrolment(outcome.deviceId, outcome.ticket.token, outcome.ticket.expiresAt))
            else -> throw refusal(outcome)
        }
    }

    override fun attestationChallenge(): ResponseEntity<Challenge> = ResponseEntity.ok(challenge(devices.attestationChallenge(device().id)))

    override fun attest(attestationRequest: AttestationRequest): ResponseEntity<Ticket> {
        val chain = decodeChain(attestationRequest.chain) ?: throw malformed("The chain is not base64url.")
        val signature = decode(attestationRequest.nonceSignature) ?: throw malformed("The signature is not base64url.")
        return when (val outcome = devices.attest(device().id, attestationRequest.challengeId, chain, signature)) {
            is AttestationOutcome.Passed -> ResponseEntity.ok(Ticket(outcome.ticket.token, outcome.ticket.expiresAt))
            else -> throw refusal(outcome)
        }
    }

    /** The long poll for the next command: 200 with its signed envelope, or 204 after [pollWait]. Needs a ticket. */
    override fun nextCommand(): ResponseEntity<CommandEnvelope> {
        val device = ticketed()
        val command = gateway.next(device.id, pollWait) ?: return ResponseEntity.noContent().build()
        return ResponseEntity.ok(CommandEnvelope(encode(command.command), encode(command.signature)))
    }

    /**
     * The device's progress on a command. Needs a ticket: the app dials only after STARTED is accepted, so no payout
     * starts on a device whose integrity is not currently vouched for.
     */
    override fun ackCommand(
        id: String,
        commandAckRequest: CommandAckRequest,
    ): ResponseEntity<Unit> {
        val device = ticketed()
        val commandId = uuid(id) ?: throw unknownCommand()
        return reply(gateway.ack(device.id, commandId, CommandAck.valueOf(commandAckRequest.state.name)))
    }

    /**
     * How a command ended. Signed, no ticket needed: a result must reach us even from a device whose ticket lapsed or
     * that was quarantined since. What it is worth is decided by [DeviceGateway], not here.
     */
    override fun commandResult(
        id: String,
        commandResultRequest: CommandResultRequest,
    ): ResponseEntity<Unit> {
        val device = device()
        val commandId = uuid(id) ?: throw unknownCommand()
        val evidence =
            commandResultRequest.evidence
                .orEmpty()
                .filterKeys { it in EVIDENCE }
                .mapValues { (_, value) -> value.take(MAX_EVIDENCE) }
        val status = CommandResultStatus.valueOf(commandResultRequest.status.name)
        return reply(gateway.report(device.id, commandId, status, commandResultRequest.reason?.take(MAX_REASON), evidence))
    }

    /** The current menu script, signed by the command key. Needs a ticket. */
    override fun menuScript(): ResponseEntity<MenuScript> {
        ticketed()
        val script =
            menuScripts.current
                ?: throw ApiProblem(HttpStatus.SERVICE_UNAVAILABLE, "menu-script-unavailable", "No signed menu script is available.")
        return ResponseEntity.ok(MenuScript(encode(script.bytes), encode(script.signature)))
    }

    override fun integrityFailed(integrityFailedRequest: IntegrityFailedRequest): ResponseEntity<Unit> {
        val device = device()
        devices.quarantine(
            device.id,
            "the device reported an integrity failure: ${integrityFailedRequest.reason.take(MAX_REASON)}",
            "device:${device.id}",
        )
        return ResponseEntity.noContent().build()
    }

    /**
     * A Telebirr SMS the device received. Stored once per transaction for the deposit matcher; the backend re-parses
     * the body itself and never uses the device's parse. Its wallet balance is also a balance reading for
     * reconciliation, unless the SMS is dated implausibly.
     */
    override fun smsEvent(smsEventRequest: SmsEventRequest): ResponseEntity<SmsReceipt> {
        val device = activeDevice()
        val receipt =
            events.receiveSms(
                DeviceSmsReport(
                    device.id,
                    smsEventRequest.dedupeKey,
                    smsEventRequest.sender,
                    smsEventRequest.receivedAt,
                    smsEventRequest.body,
                    smsEventRequest.timeSuspect ?: false,
                    smsEventRequest.source ?: "BROADCAST",
                ),
            )
        // A new debit SMS may be the evidence a payout waits for: settle it before reading the balance it states.
        if (receipt.kind == TelebirrSmsKind.DEBIT && receipt.status == InboxStatus.ACCEPTED.name) gateway.debitReceived(device.id)
        receipt.walletBalance?.let { (balance, at) -> observe(device, balance, at, BalanceSource.DEVICE_SMS) }
        return ResponseEntity.accepted().body(SmsReceipt(SmsReceipt.Status.valueOf(receipt.status)))
    }

    /** A wallet balance the device read (a `*127#` balance check, or the balance line of an SMS). */
    override fun balanceEvent(balanceEventRequest: BalanceEventRequest): ResponseEntity<BalanceReceipt> {
        val device = activeDevice()
        val balance = runCatching { Money.parse(balanceEventRequest.balance) }.getOrNull() ?: throw malformed("Bad balance.")
        val source =
            when (balanceEventRequest.source) {
                BalanceEventRequest.Source.USSD -> BalanceSource.DEVICE_USSD
                BalanceEventRequest.Source.SMS -> BalanceSource.DEVICE_SMS
            }
        if (reconciliation.wallets.isEmpty()) throw ApiProblem(HttpStatus.CONFLICT, "no-wallet", "No wallet is configured.")
        return try {
            val result =
                reconciliation.record(
                    reconciliation.wallets.single(),
                    balance,
                    balanceEventRequest.observedAt,
                    source,
                    "device:${device.id}",
                )
            ResponseEntity.ok(BalanceReceipt(BalanceReceipt.Status.valueOf(result.status.name)))
        } catch (e: InvalidObservationException) {
            throw ApiProblem(HttpStatus.UNPROCESSABLE_CONTENT, "observation-refused", e.message ?: "refused")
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
    private fun device() = request.getAttribute(DeviceAuthFilter.DEVICE) as? Device ?: throw signatureRefused()

    /** The authenticated device, if the request also carries one of its current integrity tickets. */
    private fun ticketed(): Device {
        val device = device()
        val token =
            request
                .getHeader("Authorization")
                ?.takeIf { it.startsWith(TICKET) }
                ?.removePrefix(TICKET)
                ?.trim()
        if (token.isNullOrEmpty() || !devices.validTicket(device.id, token)) {
            throw ApiProblem(HttpStatus.UNAUTHORIZED, "ticket-required", "A current integrity ticket is required.")
        }
        return device
    }

    /** Events from a quarantined device are refused: it may be compromised. */
    private fun activeDevice() = device().takeIf { it.status == DeviceStatus.ACTIVE } ?: throw quarantined()

    private fun reply(reply: CommandReply): ResponseEntity<Unit> =
        when (reply) {
            CommandReply.Accepted -> ResponseEntity.noContent().build()
            CommandReply.NotFound -> throw unknownCommand()
            is CommandReply.Refused -> throw ApiProblem(HttpStatus.CONFLICT, "command-state", reply.reason)
        }

    private fun uuid(text: String) = runCatching { UUID.fromString(text) }.getOrNull()

    private fun malformed(detail: String) = ApiProblem(HttpStatus.BAD_REQUEST, "malformed", detail)

    private fun signatureRefused() = ApiProblem(HttpStatus.UNAUTHORIZED, "request-signature", "The request signature was refused.")

    private fun unknownCommand() = ApiProblem(HttpStatus.NOT_FOUND, "unknown-command", "No such command for this device.")

    private fun quarantined() = ApiProblem(HttpStatus.LOCKED, "device-quarantined", "The device is quarantined.")

    private fun challenge(challenge: DeviceChallenge) = Challenge(challenge.id, encode(challenge.nonce), challenge.expiresAt)

    private fun refusal(outcome: AttestationOutcome): ApiProblem =
        when (outcome) {
            is AttestationOutcome.Failed ->
                ApiProblem(HttpStatus.FORBIDDEN, "attestation-failed", "The attestation failed.", mapOf("failure" to outcome.failure.name))
            is AttestationOutcome.StillQuarantined -> quarantined()
            is AttestationOutcome.Refused ->
                when (outcome.failure) {
                    RequestFailure.SIGNATURE_INVALID, RequestFailure.DEVICE_UNKNOWN -> signatureRefused()
                    RequestFailure.ENROLMENT_CODE_INVALID ->
                        ApiProblem(HttpStatus.FORBIDDEN, "enrolment-code", "The enrolment code is unknown, expired or already used.")
                    RequestFailure.ALREADY_ENROLLED -> ApiProblem(HttpStatus.CONFLICT, "already-enrolled", "This key is already enrolled.")
                    else -> ApiProblem(HttpStatus.CONFLICT, "challenge", "The challenge is used, expired or unknown.")
                }
            is AttestationOutcome.Passed -> error("not a refusal")
        }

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
