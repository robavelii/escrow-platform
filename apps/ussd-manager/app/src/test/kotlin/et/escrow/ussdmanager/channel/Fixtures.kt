package et.escrow.ussdmanager.channel

import et.escrow.ussdmanager.api.ApiConfig
import et.escrow.ussdmanager.api.DeviceApi
import et.escrow.ussdmanager.api.Envelope
import et.escrow.ussdmanager.api.RequestSigner
import et.escrow.ussdmanager.device.Attestor
import et.escrow.ussdmanager.device.DeviceKey
import et.escrow.ussdmanager.journal.AesGcmCipher
import okhttp3.CertificatePinner
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.json.JSONObject
import java.net.InetAddress
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.KeyGenerator

fun ecKeys(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

fun sign(
    keys: KeyPair,
    data: ByteArray,
): ByteArray =
    Signature.getInstance("SHA256withECDSA").run {
        initSign(keys.private)
        update(data)
        sign()
    }

fun verifies(
    key: PublicKey,
    data: ByteArray,
    signature: ByteArray,
): Boolean =
    Signature.getInstance("SHA256withECDSA").run {
        initVerify(key)
        update(data)
        verify(signature)
    }

/** A device key held in memory instead of Android Keystore. */
class TestDeviceKey(
    val keys: KeyPair = ecKeys(),
) : DeviceKey {
    override val publicKey: ByteArray get() = keys.public.encoded

    override fun sign(data: ByteArray) = sign(keys, data)
}

/** Records the challenges it was asked to attest; returns a recognisable fake chain. */
class TestAttestor(
    private val key: TestDeviceKey = TestDeviceKey(),
) : Attestor {
    val challenges = CopyOnWriteArrayList<ByteArray>()

    override fun createDeviceKey(challenge: ByteArray): List<ByteArray> {
        challenges += challenge
        return listOf(key.publicKey, byteArrayOf(2))
    }

    override fun attest(challenge: ByteArray): List<ByteArray> {
        challenges += challenge
        return listOf(byteArrayOf(9) + challenge, byteArrayOf(2))
    }

    override fun deviceKey(): DeviceKey = key
}

fun testCipher() =
    KeyGenerator
        .getInstance("AES")
        .apply { init(256) }
        .generateKey()
        .let { key -> AesGcmCipher { key } }

/** The backend's command key and how it signs commands. */
class CommandSigner(
    val keys: KeyPair = ecKeys(),
) {
    fun envelope(json: JSONObject): Envelope {
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        return Envelope(bytes, sign(keys, bytes))
    }

    fun payout(
        deviceId: String,
        id: String = UUID.randomUUID().toString(),
        issuedAt: Instant = Instant.now(),
        expiresAt: Instant = issuedAt.plusSeconds(300),
        amount: String = "4950.00",
        recipient: String = "251900000000",
    ): JSONObject =
        JSONObject()
            .put("id", id)
            .put("deviceId", deviceId)
            .put("type", "PAYOUT")
            .put("issuedAt", issuedAt.toString())
            .put("expiresAt", expiresAt.toString())
            .put(
                "payload",
                JSONObject()
                    .put(
                        "intentId",
                        UUID.randomUUID().toString(),
                    ).put("recipient", recipient)
                    .put("amount", amount)
                    .put("currency", "ETB")
                    .put("menuScript", "1"),
            )
}

/** An HTTPS MockWebServer and a client that trusts it and pins its key (plus a backup pin). */
class TlsServer : AutoCloseable {
    private val serverCertificate = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
    val server =
        MockWebServer().apply {
            useHttps(
                HandshakeCertificates
                    .Builder()
                    .heldCertificate(serverCertificate)
                    .build()
                    .sslSocketFactory(),
                false,
            )
        }
    private val clientTrust = HandshakeCertificates.Builder().addTrustedCertificate(serverCertificate.certificate).build()
    val pin: String = CertificatePinner.pin(serverCertificate.certificate)
    val backupPin = "sha256/" + Base64.getEncoder().encodeToString(ByteArray(32) { 1 })

    init {
        // One address only: okhttp tries every address a name resolves to, so a pin failure on 127.0.0.1 would be
        // reported as the connection refused on ::1 where nothing listens.
        server.start(LOOPBACK, 0)
    }

    fun api(pins: List<String> = listOf(pin, backupPin)) =
        DeviceApi(
            ApiConfig(server.url("/"), pins),
            OkHttpClient
                .Builder()
                .sslSocketFactory(clientTrust.sslSocketFactory(), clientTrust.trustManager)
                .dns(
                    object : Dns {
                        override fun lookup(hostname: String) = listOf(LOOPBACK)
                    },
                ),
        )

    override fun close() = server.shutdown()

    private companion object {
        val LOOPBACK: InetAddress = InetAddress.getByAddress("localhost", byteArrayOf(127, 0, 0, 1))
    }
}

/**
 * A backend that follows DEVICE_API.md: it checks every signed request against the device key, issues tickets on
 * attestation, serves queued commands and records acks and results.
 */
class FakeBackend(
    private val deviceId: String,
    private val deviceKey: PublicKey,
) : Dispatcher() {
    val commands = ConcurrentLinkedQueue<Envelope>()
    val acks = CopyOnWriteArrayList<Pair<String, String>>()
    val results = CopyOnWriteArrayList<JSONObject>()
    val attestations = CopyOnWriteArrayList<JSONObject>()
    val badSignatures = CopyOnWriteArrayList<String>()
    val smsEvents = CopyOnWriteArrayList<JSONObject>()

    @Volatile var failNextSms = 0

    @Volatile var attestationOutcome: Int = 200

    @Volatile var ticketRequired = false

    @Volatile var failNextResults = 0

    /** The envelope `GET /menu-script` serves; 503 while null. */
    @Volatile var menuScript: String? = null

    val balances = CopyOnWriteArrayList<JSONObject>()

    /** SMS and BALANCE, in the order they arrived. */
    val order = CopyOnWriteArrayList<String>()
    val integrityFailures = CopyOnWriteArrayList<String>()
    val enrolments = CopyOnWriteArrayList<JSONObject>()

    /** The one code enrolment accepts. */
    var enrolmentCode = "7K3QX9MZP2DW"
    var ticketSeconds = 900L
    private val nonces = mutableMapOf<String, ByteArray>()
    private var issued = 0

    override fun dispatch(request: RecordedRequest): MockResponse {
        val path = request.path ?: return MockResponse().setResponseCode(404)
        val body = request.body.readByteArray()
        // Enrolment is unsigned: the device has no key the backend knows yet.
        if (path.endsWith("/enrolment/challenge")) return challenge()
        if (path.endsWith("/enrolment")) return enrol(JSONObject(String(body)))
        if (!signedProperly(request, path, body)) {
            badSignatures += path
            return problem(401, "request-signature")
        }
        return when {
            path.endsWith("/attestation/challenge") -> challenge()
            path.endsWith("/attestation") -> attest(JSONObject(String(body)))
            path.endsWith("/commands/next") ->
                when {
                    request.getHeader("Authorization")?.startsWith("Ticket ") != true -> problem(401, "ticket-required")
                    ticketRequired -> problem(401, "ticket-required").also { ticketRequired = false }
                    else ->
                        commands.poll()?.let {
                            json(
                                200,
                                JSONObject()
                                    .put(
                                        "command",
                                        RequestSigner.b64(it.command),
                                    ).put("signature", RequestSigner.b64(it.signature)),
                            )
                        } ?: MockResponse().setResponseCode(204)
                }
            path.contains("/commands/") && path.endsWith("/ack") -> {
                acks += path.substringAfter("/commands/").substringBefore("/ack") to JSONObject(String(body)).getString("state")
                MockResponse().setResponseCode(204)
            }
            path.contains("/commands/") && path.endsWith("/result") -> {
                if (failNextResults > 0) {
                    failNextResults--
                    return MockResponse().setResponseCode(503)
                }
                results += JSONObject(String(body)).put("id", path.substringAfter("/commands/").substringBefore("/result"))
                MockResponse().setResponseCode(204)
            }
            path.endsWith("/menu-script") ->
                when {
                    request.getHeader("Authorization")?.startsWith("Ticket ") != true -> problem(401, "ticket-required")
                    else -> menuScript?.let { MockResponse().setResponseCode(200).setBody(it) } ?: problem(503, "menu-script-unavailable")
                }
            path.endsWith("/events/balance") -> {
                order += "BALANCE"
                balances += JSONObject(String(body))
                json(200, JSONObject().put("status", "MATCHED"))
            }
            path.endsWith("/events/integrity-failed") -> {
                integrityFailures += JSONObject(String(body)).getString("reason")
                MockResponse().setResponseCode(204)
            }
            path.endsWith("/events/sms") -> {
                if (failNextSms > 0) {
                    failNextSms--
                    return MockResponse().setResponseCode(503)
                }
                order += "SMS"
                smsEvents += JSONObject(String(body))
                MockResponse().setResponseCode(204)
            }
            else -> MockResponse().setResponseCode(404)
        }
    }

    private fun challenge(): MockResponse {
        val nonce = ByteArray(32) { (issued + it).toByte() }
        val id = "challenge-${++issued}"
        nonces[id] = nonce
        return json(
            200,
            JSONObject()
                .put("challengeId", id)
                .put("nonce", RequestSigner.b64(nonce))
                .put("expiresAt", Instant.now().plusSeconds(300).toString()),
        )
    }

    private fun enrol(body: JSONObject): MockResponse {
        enrolments += body
        nonces.remove(body.getString("challengeId")) ?: return problem(409, "challenge")
        if (attestationOutcome == 403) {
            return json(403, JSONObject().put("type", "urn:escrow:problem:attestation-failed").put("failure", "BOOTLOADER_UNLOCKED"))
        }
        if (body.getString("enrolmentCode") != enrolmentCode) return problem(403, "enrolment-code")
        return json(
            201,
            JSONObject()
                .put("deviceId", deviceId)
                .put("ticket", "ticket-${++issued}")
                .put("ticketExpiresAt", Instant.now().plusSeconds(ticketSeconds).toString()),
        )
    }

    private fun attest(body: JSONObject): MockResponse {
        attestations += body
        val nonce = nonces.remove(body.getString("challengeId")) ?: return problem(409, "challenge")
        if (!verifies(deviceKey, nonce, RequestSigner.unb64(body.getString("nonceSignature")))) return problem(401, "request-signature")
        return when (attestationOutcome) {
            200 ->
                json(
                    200,
                    JSONObject()
                        .put(
                            "ticket",
                            "ticket-${++issued}",
                        ).put("ticketExpiresAt", Instant.now().plusSeconds(ticketSeconds).toString()),
                )
            403 -> json(403, JSONObject().put("type", "urn:escrow:problem:attestation-failed").put("failure", "BOOTLOADER_UNLOCKED"))
            else -> problem(attestationOutcome, "device-quarantined")
        }
    }

    private fun signedProperly(
        request: RecordedRequest,
        path: String,
        body: ByteArray,
    ): Boolean {
        if (request.getHeader("X-Device-Id") != deviceId) return false
        val canonical =
            RequestSigner.canonical(
                request.method!!,
                path,
                request.getHeader("X-Device-Timestamp") ?: return false,
                request.getHeader("X-Device-Nonce") ?: return false,
                body,
            )
        val signature = request.getHeader("X-Device-Signature") ?: return false
        return verifies(deviceKey, canonical.toByteArray(), RequestSigner.unb64(signature))
    }

    private fun json(
        code: Int,
        body: JSONObject,
    ) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body.toString())

    private fun problem(
        code: Int,
        type: String,
    ) = json(code, JSONObject().put("type", "urn:escrow:problem:$type"))
}
