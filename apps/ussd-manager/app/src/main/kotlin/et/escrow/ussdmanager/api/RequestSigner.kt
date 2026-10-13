package et.escrow.ussdmanager.api

import et.escrow.ussdmanager.device.DeviceKey
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.util.Base64

/** Signs device API requests as DEVICE_API.md "Signed requests" specifies. */
class RequestSigner(
    val deviceId: String,
    private val key: DeviceKey,
    private val clock: Clock = Clock.systemUTC(),
    private val random: SecureRandom = SecureRandom(),
) {
    fun headers(
        method: String,
        pathAndQuery: String,
        body: ByteArray,
    ): Map<String, String> {
        val timestamp = clock.millis().toString()
        val nonce = b64(ByteArray(16).also(random::nextBytes))
        val signature = key.sign(canonical(method, pathAndQuery, timestamp, nonce, body).toByteArray(Charsets.UTF_8))
        return mapOf(
            "X-Device-Id" to deviceId,
            "X-Device-Timestamp" to timestamp,
            "X-Device-Nonce" to nonce,
            "X-Device-Signature" to b64(signature),
        )
    }

    /** The device key's signature over a challenge nonce, for re-attestation. */
    fun signNonce(nonce: ByteArray): String = b64(key.sign(nonce))

    companion object {
        const val VERSION = "ESCROW-DEVICE-V1"

        fun canonical(
            method: String,
            pathAndQuery: String,
            timestamp: String,
            nonce: String,
            body: ByteArray,
        ) = listOf(VERSION, method.uppercase(), pathAndQuery, timestamp, nonce, sha256Hex(body)).joinToString("\n")

        fun sha256Hex(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        fun b64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

        fun unb64(text: String): ByteArray = Base64.getUrlDecoder().decode(text)
    }
}
