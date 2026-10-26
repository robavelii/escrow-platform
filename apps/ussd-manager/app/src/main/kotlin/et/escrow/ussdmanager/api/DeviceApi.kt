package et.escrow.ussdmanager.api

import et.escrow.ussdmanager.sms.SmsEvent
import okhttp3.CertificatePinner
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.time.Instant
import java.util.concurrent.TimeUnit

/** Where the device API is and which TLS keys it may present. */
class ApiConfig(
    val baseUrl: HttpUrl,
    val pins: List<String>,
) {
    init {
        require(baseUrl.isHttps) { "the device API must be HTTPS" }
        require(pins.size >= 2 && pins.all { it.startsWith("sha256/") }) { "at least two sha256/ pins are required (primary and backup)" }
    }

    companion object {
        /** From build configuration; null when it is incomplete, in which case the app talks to nothing. */
        fun from(
            baseUrl: String,
            pins: String,
        ): ApiConfig? =
            runCatching {
                ApiConfig(baseUrl.toHttpUrlOrNull()!!, pins.split(',').map { it.trim() }.filter { it.isNotEmpty() })
            }.getOrNull()
    }
}

/** An integrity ticket. The token is a bearer secret and never printed. */
data class Ticket(
    val token: String,
    val expiresAt: Instant,
) {
    override fun toString() = "Ticket(expiresAt=$expiresAt)"
}

data class Challenge(
    val id: String,
    val nonce: ByteArray,
    val expiresAt: Instant,
)

sealed interface EnrolResult {
    data class Enrolled(
        val deviceId: String,
        val ticket: Ticket,
    ) : EnrolResult

    data class AttestationFailed(
        val failure: String,
    ) : EnrolResult

    data class Refused(
        val reason: String,
    ) : EnrolResult
}

sealed interface AttestResult {
    data class Passed(
        val ticket: Ticket,
    ) : AttestResult

    /** The attestation failed and the backend has quarantined this device. */
    data class Failed(
        val failure: String,
    ) : AttestResult

    /** Passed, but the device waits for an operator release. */
    data object Quarantined : AttestResult

    data class Refused(
        val reason: String,
    ) : AttestResult
}

/** A command as it arrives: the exact signed bytes and the signature over them. */
class Envelope(
    val command: ByteArray,
    val signature: ByteArray,
)

sealed interface Poll {
    data class Received(
        val envelope: Envelope,
    ) : Poll

    data object Empty : Poll

    data object TicketRequired : Poll
}

class DeviceApiException(
    message: String,
) : IOException(message)

/**
 * The device API client (DEVICE_API.md). TLS is pinned to the configured keys on top of the system trust store, so a
 * mis-issued or intercepting certificate is refused. Signed requests carry the [RequestSigner]'s headers.
 */
class DeviceApi(
    private val config: ApiConfig,
    builder: OkHttpClient.Builder = OkHttpClient.Builder(),
) {
    private val client: OkHttpClient =
        builder
            .certificatePinner(CertificatePinner.Builder().apply { config.pins.forEach { add(config.baseUrl.host, it) } }.build())
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(LONG_POLL_SECONDS + 10, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()

    fun enrolmentChallenge(): Challenge = challenge(call("POST", "enrolment/challenge", JSONObject(), signer = null, ticket = null))

    fun enrol(
        challengeId: String,
        chain: List<ByteArray>,
        label: String,
        enrolmentCode: String,
    ): EnrolResult {
        val body =
            JSONObject()
                .put("challengeId", challengeId)
                .put("chain", JSONArray(chain.map(RequestSigner::b64)))
                .put("label", label)
                .put("enrolmentCode", enrolmentCode)
        return call("POST", "enrolment", body, signer = null, ticket = null).use { response ->
            when (response.code) {
                201 -> {
                    val json = json(response)
                    EnrolResult.Enrolled(json.getString("deviceId"), ticket(json))
                }
                // 403 is both a refused attestation and a wrong, used or expired code: the problem type tells which.
                403 -> {
                    val problem = runCatching { json(response) }.getOrDefault(JSONObject())
                    val type = problem.optString("type", "status 403")
                    if (type.endsWith("attestation-failed")) {
                        EnrolResult.AttestationFailed(problem.optString("failure", "UNKNOWN"))
                    } else {
                        EnrolResult.Refused(type)
                    }
                }
                else -> EnrolResult.Refused(problemType(response))
            }
        }
    }

    fun attestationChallenge(signer: RequestSigner): Challenge =
        challenge(call("POST", "attestation/challenge", JSONObject(), signer, ticket = null))

    fun attest(
        signer: RequestSigner,
        challengeId: String,
        chain: List<ByteArray>,
        nonceSignature: String,
    ): AttestResult {
        val body =
            JSONObject()
                .put("challengeId", challengeId)
                .put("chain", JSONArray(chain.map(RequestSigner::b64)))
                .put("nonceSignature", nonceSignature)
        return call("POST", "attestation", body, signer, ticket = null).use { response ->
            when (response.code) {
                200 -> AttestResult.Passed(ticket(json(response)))
                403 -> AttestResult.Failed(json(response).optString("failure", "UNKNOWN"))
                423 -> AttestResult.Quarantined
                else -> AttestResult.Refused(problemType(response))
            }
        }
    }

    /** Long poll for the next command. */
    fun nextCommand(
        signer: RequestSigner,
        ticket: Ticket,
    ): Poll =
        call("GET", "commands/next", null, signer, ticket).use { response ->
            when (response.code) {
                200 -> {
                    val json = json(response)
                    Poll.Received(
                        Envelope(RequestSigner.unb64(json.getString("command")), RequestSigner.unb64(json.getString("signature"))),
                    )
                }
                204 -> Poll.Empty
                401 -> if (problemType(response).endsWith("ticket-required")) Poll.TicketRequired else throw unexpected(response)
                else -> throw unexpected(response)
            }
        }

    fun ack(
        signer: RequestSigner,
        ticket: Ticket,
        commandId: String,
        state: String,
    ) = expectOk(call("POST", "commands/$commandId/ack", JSONObject().put("state", state), signer, ticket))

    fun result(
        signer: RequestSigner,
        ticket: Ticket?,
        commandId: String,
        status: String,
        reason: String?,
        evidence: Map<String, String> = emptyMap(),
    ) = expectOk(
        call(
            "POST",
            "commands/$commandId/result",
            JSONObject().put("status", status).put("reason", reason ?: JSONObject.NULL).put("evidence", JSONObject(evidence)),
            signer,
            ticket,
        ),
    )

    /** Signed, no ticket: SMS evidence keeps flowing while a ticket is refreshed. The backend dedupes on [SmsEvent.dedupeKey]. */
    fun smsEvent(
        signer: RequestSigner,
        event: SmsEvent,
    ) {
        val parsed = event.parsed
        val fields =
            JSONObject()
                .put("kind", parsed.kind.name)
                .putOpt("amount", parsed.amount)
                .putOpt("balance", parsed.balance)
                .putOpt("otherBalance", parsed.otherBalance)
                .putOpt("transactionId", parsed.transactionId)
                .putOpt("counterpartyName", parsed.counterpartyName)
                .putOpt("counterpartyPhone", parsed.counterpartyPhone)
                .putOpt("serviceFee", parsed.serviceFee)
                .putOpt("vat", parsed.vat)
                .putOpt("occurredAt", parsed.occurredAt?.toString())
        val body =
            JSONObject()
                .put("dedupeKey", event.dedupeKey)
                .put("sender", event.sender)
                .put("receivedAt", event.receivedAt.toString())
                .put("body", event.body)
                .put("timeSuspect", event.timeSuspect)
                .put("source", event.source.name)
                .put("parsed", fields)
        expectOk(call("POST", "events/sms", body, signer, ticket = null))
    }

    /**
     * The current menu script envelope as served (`{"script", "signature"}`). Verified by the menu script store, which
     * installs only a newer script signed by the command key, never by this call.
     */
    fun menuScript(
        signer: RequestSigner,
        ticket: Ticket,
    ): String =
        call("GET", "menu-script", null, signer, ticket).use { response ->
            if (response.code != 200) throw unexpected(response)
            response.body.string()
        }

    /** A wallet balance this device read (`USSD` from a `*127#` check, `SMS` from a message). The backend's verdict. */
    fun balanceEvent(
        signer: RequestSigner,
        balance: String,
        observedAt: Instant,
        source: String,
    ): String =
        call(
            "POST",
            "events/balance",
            JSONObject().put("balance", balance).put("observedAt", observedAt.toString()).put("source", source),
            signer,
            ticket = null,
        ).use { response ->
            if (response.code != 200) throw unexpected(response)
            json(response).optString("status", "")
        }

    fun reportIntegrityFailure(
        signer: RequestSigner,
        reason: String,
    ) = expectOk(call("POST", "events/integrity-failed", JSONObject().put("reason", reason), signer, ticket = null))

    private fun call(
        method: String,
        path: String,
        body: JSONObject?,
        signer: RequestSigner?,
        ticket: Ticket?,
    ): Response {
        val url =
            config.baseUrl
                .newBuilder()
                .addPathSegments("device/v1/$path")
                .build()
        val bytes = body?.toString()?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
        val request =
            Request
                .Builder()
                .url(url)
                .method(method, if (method == "GET") null else bytes.toRequestBody(JSON))
                .apply {
                    signer?.headers(method, url.encodedPath + (url.encodedQuery?.let { "?$it" } ?: ""), bytes)?.forEach { (k, v) ->
                        header(k, v)
                    }
                    ticket?.let { header("Authorization", "Ticket ${it.token}") }
                }.build()
        return client.newCall(request).execute()
    }

    private fun challenge(response: Response): Challenge =
        response.use {
            if (it.code != 200) throw unexpected(it)
            val json = json(it)
            Challenge(
                json.getString("challengeId"),
                RequestSigner.unb64(json.getString("nonce")),
                Instant.parse(json.getString("expiresAt")),
            )
        }

    private fun ticket(json: JSONObject) = Ticket(json.getString("ticket"), Instant.parse(json.getString("ticketExpiresAt")))

    private fun expectOk(response: Response) =
        response.use {
            if (it.code !in 200..299) throw unexpected(it)
        }

    private fun json(response: Response) = JSONObject(response.body.string().ifEmpty { throw DeviceApiException("empty response") })

    private fun problemType(response: Response): String =
        runCatching {
            json(response).optString("type", "status ${response.code}")
        }.getOrDefault("status ${response.code}")

    private fun unexpected(response: Response) = DeviceApiException("device API answered ${response.code} (${problemType(response)})")

    companion object {
        const val LONG_POLL_SECONDS = 30L
        private val JSON = "application/json".toMediaType()
    }
}
