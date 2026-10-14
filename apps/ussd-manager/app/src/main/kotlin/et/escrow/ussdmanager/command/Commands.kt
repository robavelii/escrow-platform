package et.escrow.ussdmanager.command

import et.escrow.ussdmanager.api.Envelope
import org.json.JSONObject
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID

enum class CommandType { PAYOUT, BALANCE_CHECK }

data class Command(
    val id: String,
    val type: CommandType,
    val issuedAt: Instant,
    val expiresAt: Instant,
    /**
     * Validated per type: PAYOUT has intentId, recipient, amount, currency and menuScript (the menu script version it
     * must run with); BALANCE_CHECK has nothing.
     */
    val payload: Map<String, String>,
) {
    /** Redacted: payloads hold phone numbers. */
    override fun toString() = "Command($id, $type)"
}

sealed interface Verification {
    data class Valid(
        val command: Command,
    ) : Verification

    /** Not executed. [id] is null when the envelope could not even be read. [replay] marks an id already seen. */
    data class Invalid(
        val id: String?,
        val reason: String,
        val replay: Boolean = false,
    ) : Verification
}

/**
 * Checks a command exactly as DEVICE_API.md requires before anything runs: the command key's signature over the
 * exact bytes, this device, not expired and not from the future, never seen before, and a valid payload for a known
 * type. Without a command key nothing is ever valid.
 */
class CommandVerifier(
    private val commandKey: PublicKey?,
    private val deviceId: String,
    private val clock: Clock = Clock.systemUTC(),
) {
    fun verify(
        envelope: Envelope,
        seen: (String) -> Boolean,
    ): Verification {
        val key = commandKey ?: return Verification.Invalid(null, "no command key configured")
        val signed =
            try {
                Signature.getInstance("SHA256withECDSA").run {
                    initVerify(key)
                    update(envelope.command)
                    verify(envelope.signature)
                }
            } catch (e: Exception) {
                false
            }
        if (!signed) return Verification.Invalid(null, "signature does not verify")

        val json =
            runCatching { JSONObject(String(envelope.command, Charsets.UTF_8)) }.getOrNull()
                ?: return Verification.Invalid(null, "unreadable command")
        val id =
            json.optString("id").takeIf { runCatching { UUID.fromString(it) }.isSuccess }
                ?: return Verification.Invalid(null, "command without a valid id")
        if (seen(id)) return Verification.Invalid(id, "command $id was already received", replay = true)
        if (json.optString("deviceId") != deviceId) return Verification.Invalid(id, "command is for another device")

        val now = clock.instant()
        val issuedAt = instant(json, "issuedAt") ?: return Verification.Invalid(id, "no issuedAt")
        val expiresAt = instant(json, "expiresAt") ?: return Verification.Invalid(id, "no expiresAt")
        if (!now.isBefore(expiresAt)) return Verification.Invalid(id, "command expired")
        if (issuedAt.isAfter(now.plus(CLOCK_SKEW))) return Verification.Invalid(id, "command issued in the future")
        if (Duration.between(issuedAt, expiresAt) > MAX_LIFETIME) return Verification.Invalid(id, "command lives too long")

        val type =
            runCatching { CommandType.valueOf(json.optString("type")) }.getOrNull()
                ?: return Verification.Invalid(id, "unknown command type")
        val payload = json.optJSONObject("payload") ?: JSONObject()
        val fields = payload.keys().asSequence().associateWith { payload.optString(it) }
        val problem = validate(type, fields)
        if (problem != null) return Verification.Invalid(id, problem)
        return Verification.Valid(Command(id, type, issuedAt, expiresAt, fields))
    }

    private fun validate(
        type: CommandType,
        payload: Map<String, String>,
    ): String? =
        when (type) {
            CommandType.BALANCE_CHECK -> null
            CommandType.PAYOUT ->
                when {
                    runCatching { UUID.fromString(payload["intentId"]) }.isFailure -> "payout without an intent id"
                    !MSISDN.matches(payload["recipient"].orEmpty()) -> "payout to an invalid recipient"
                    !AMOUNT.matches(
                        payload["amount"].orEmpty(),
                    ) ||
                        payload["amount"]!!.all { it == '0' || it == '.' } -> "payout with an invalid amount"
                    payload["currency"] != "ETB" -> "payout not in ETB"
                    !SCRIPT_VERSION.matches(payload["menuScript"].orEmpty()) -> "payout without a menu script version"
                    else -> null
                }
        }

    private fun instant(
        json: JSONObject,
        field: String,
    ): Instant? = runCatching { Instant.parse(json.getString(field)) }.getOrNull()

    companion object {
        val CLOCK_SKEW: Duration = Duration.ofSeconds(60)
        val MAX_LIFETIME: Duration = Duration.ofMinutes(10)
        private val MSISDN = Regex("^(?:2519\\d{8}|09\\d{8}|07\\d{8}|2517\\d{8})$")
        private val AMOUNT = Regex("^\\d{1,9}(?:\\.\\d{1,2})?$")
        private val SCRIPT_VERSION = Regex("^[1-9]\\d{0,5}$")

        /** The command key from build configuration (base64 SPKI), or null when absent or unreadable. */
        fun commandKey(encoded: String): PublicKey? =
            runCatching { KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(encoded))) }.getOrNull()
    }
}
