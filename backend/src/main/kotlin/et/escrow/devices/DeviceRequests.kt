package et.escrow.devices

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID

/** A device request as received: its signing headers (absent ones null) and the exact body bytes. */
class SignedDeviceRequest(
    val method: String,
    /** Path including the query string, exactly as requested, e.g. `/device/v1/commands/next`. */
    val pathAndQuery: String,
    val deviceId: String?,
    val timestamp: String?,
    val nonce: String?,
    val signature: String?,
    val body: ByteArray,
)

sealed interface DeviceAuthentication {
    data class Authenticated(
        val device: Device,
    ) : DeviceAuthentication

    /** Refused with [reason]. The reason is for logs; the device only learns that the signature was refused. */
    data class Refused(
        val reason: String,
    ) : DeviceAuthentication
}

/**
 * Authenticates signed device requests (DEVICE_API.md, "Signed requests"): the device exists, its key signed the
 * canonical text of exactly this request, the timestamp is within [window] of our clock, and the nonce has not been
 * seen from this device before. The signature is checked before the nonce is stored, so nobody without the device key
 * can fill the nonce table or burn a device's nonces.
 */
@Service
class DeviceRequests(
    private val jdbc: JdbcClient,
    private val devices: Devices,
    @param:Value("\${devices.requests.window:PT60S}") private val window: Duration,
) {
    @Transactional
    fun authenticate(
        request: SignedDeviceRequest,
        now: Instant = Instant.now(),
    ): DeviceAuthentication {
        val id = request.deviceId?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: return refused("no or malformed device id")
        val device = devices.find(id) ?: return refused("unknown device")
        val timestamp = request.timestamp?.toLongOrNull() ?: return refused("no or malformed timestamp")
        if (Duration.between(Instant.ofEpochMilli(timestamp), now).abs() > window) return refused("timestamp outside the window")
        val nonce = request.nonce?.let(::decode)?.takeIf { it.size == NONCE_BYTES } ?: return refused("no or malformed nonce")
        val signature = request.signature?.let(::decode) ?: return refused("no or malformed signature")
        val canonical = canonical(request.method, request.pathAndQuery, request.timestamp, request.nonce, request.body)
        if (!devices.verifySignature(device, canonical.toByteArray(Charsets.UTF_8), signature)) return refused("bad signature")
        val fresh =
            jdbc
                .sql("INSERT INTO device_request_nonces (device_id, nonce) VALUES (:device, :nonce) ON CONFLICT DO NOTHING")
                .param("device", id)
                .param("nonce", nonce)
                .update() == 1
        if (!fresh) return refused("nonce already used")
        return DeviceAuthentication.Authenticated(device)
    }

    /** Forgets nonces old enough that their requests fall outside the timestamp window anyway. */
    @Transactional
    fun pruneNonces(olderThan: Duration = Duration.ofMinutes(10)): Int =
        jdbc
            .sql("DELETE FROM device_request_nonces WHERE seen_at < now() - CAST(:age AS interval)")
            .param("age", "${olderThan.toSeconds()} seconds")
            .update()

    private fun refused(reason: String): DeviceAuthentication = DeviceAuthentication.Refused(reason)

    private fun decode(text: String): ByteArray? = runCatching { Base64.getUrlDecoder().decode(text) }.getOrNull()

    companion object {
        const val VERSION = "ESCROW-DEVICE-V1"
        private const val NONCE_BYTES = 16

        /** The text a device signs, exactly as DEVICE_API.md defines it (and the app's `RequestSigner` builds it). */
        fun canonical(
            method: String,
            pathAndQuery: String,
            timestamp: String,
            nonce: String,
            body: ByteArray,
        ) = listOf(VERSION, method.uppercase(), pathAndQuery, timestamp, nonce, sha256Hex(body)).joinToString("\n")

        private fun sha256Hex(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}

@Component
@ConditionalOnProperty(prefix = "devices.requests.prune", name = ["enabled"], havingValue = "true", matchIfMissing = true)
class DeviceNoncePruneJob(
    private val requests: DeviceRequests,
) {
    @Scheduled(
        fixedDelayString = "\${devices.requests.prune.interval:PT5M}",
        initialDelayString = "\${devices.requests.prune.initial-delay:PT5M}",
    )
    fun run() {
        val pruned = requests.pruneNonces()
        if (pruned > 0) log.debug("pruned {} device request nonces", pruned)
    }

    private companion object {
        val log = LoggerFactory.getLogger(DeviceNoncePruneJob::class.java)
    }
}
