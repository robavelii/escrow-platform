package et.escrow.ussdmanager.device

import et.escrow.ussdmanager.api.DeviceApi
import et.escrow.ussdmanager.api.EnrolResult
import et.escrow.ussdmanager.api.Ticket
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.time.Clock
import java.time.Instant

/**
 * Who this phone is to the backend once enrolled. Kept in no-backup storage: a backup restored onto another phone never
 * carries an enrolment, and the device key it would need never leaves this phone's hardware anyway.
 */
class DeviceState(
    private val file: File,
) {
    data class Enrolled(
        val deviceId: String,
        val label: String,
        val enrolledAt: Instant,
    )

    @Synchronized
    fun current(): Enrolled? =
        runCatching {
            if (!file.exists()) return null
            val json = JSONObject(file.readText())
            Enrolled(json.getString("deviceId"), json.getString("label"), Instant.parse(json.getString("enrolledAt")))
        }.getOrNull()

    @Synchronized
    fun save(enrolled: Enrolled) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(
            JSONObject()
                .put("deviceId", enrolled.deviceId)
                .put("label", enrolled.label)
                .put("enrolledAt", enrolled.enrolledAt.toString())
                .toString(),
        )
        check(tmp.renameTo(file)) { "could not save the enrolment" }
    }
}

/** What an enrolment attempt came to, in words an operator acts on. */
sealed interface EnrolmentOutcome {
    data class Enrolled(
        val deviceId: String,
        val ticket: Ticket,
    ) : EnrolmentOutcome

    data class Refused(
        val message: String,
    ) : EnrolmentOutcome
}

/**
 * Enrols this phone with a one-time code from the console (DEVICE_API.md, "Enrolment"): a fresh challenge, a new
 * hardware device key attested over it, and the code that ties the phone to the operator who issued it. A phone that
 * fails attestation is not enrolled, whatever the code.
 */
class Enroller(
    private val api: DeviceApi,
    private val attestor: Attestor,
    private val state: DeviceState,
    private val clock: Clock = Clock.systemUTC(),
) {
    fun enrol(
        code: String,
        label: String,
    ): EnrolmentOutcome {
        val normalised = code.uppercase().filter { it.isLetterOrDigit() }
        if (normalised.length != CODE_LENGTH) return EnrolmentOutcome.Refused("An enrolment code has $CODE_LENGTH letters and digits.")
        val name = label.trim().ifEmpty { "Payment phone" }.take(MAX_LABEL)
        return try {
            val challenge = api.enrolmentChallenge()
            val chain = attestor.createDeviceKey(challenge.nonce)
            when (val result = api.enrol(challenge.id, chain, name, normalised)) {
                is EnrolResult.Enrolled -> {
                    state.save(DeviceState.Enrolled(result.deviceId, name, clock.instant()))
                    EnrolmentOutcome.Enrolled(result.deviceId, result.ticket)
                }
                is EnrolResult.AttestationFailed ->
                    EnrolmentOutcome.Refused("The server refused this phone's attestation (${result.failure}).")
                is EnrolResult.Refused -> EnrolmentOutcome.Refused(refusal(result.reason))
            }
        } catch (e: IOException) {
            EnrolmentOutcome.Refused("The server could not be reached. Check the connection and try again.")
        }
    }

    private fun refusal(type: String): String =
        when {
            type.endsWith("enrolment-code") -> "The code is wrong, used or expired. Issue a new one in the console."
            type.endsWith("already-enrolled") -> "This phone is already enrolled."
            type.endsWith("challenge") -> "The enrolment took too long. Try again."
            type.endsWith("rate-limited") -> "Too many attempts. Wait a minute and try again."
            else -> "The server refused the enrolment ($type)."
        }

    private companion object {
        const val CODE_LENGTH = 12
        const val MAX_LABEL = 60
    }
}
