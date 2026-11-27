package et.escrow.notify

import java.math.BigInteger
import java.net.URI
import java.nio.ByteBuffer
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import java.time.Instant
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** P-256 keys as Web Push carries them: an uncompressed point (65 bytes) for a public key, 32 bytes for a private one. */
internal object P256 {
    val spec: ECParameterSpec =
        AlgorithmParameters
            .getInstance("EC")
            .apply { init(ECGenParameterSpec("secp256r1")) }
            .getParameterSpec(ECParameterSpec::class.java)

    private val keys = KeyFactory.getInstance("EC")

    fun publicKey(point: ByteArray): ECPublicKey {
        require(point.size == 65 && point[0] == 4.toByte()) { "not an uncompressed P-256 point" }
        val x = BigInteger(1, point.copyOfRange(1, 33))
        val y = BigInteger(1, point.copyOfRange(33, 65))
        return keys.generatePublic(ECPublicKeySpec(ECPoint(x, y), spec)) as ECPublicKey
    }

    fun privateKey(d: ByteArray): ECPrivateKey = keys.generatePrivate(ECPrivateKeySpec(BigInteger(1, d), spec)) as ECPrivateKey

    fun bytes(key: ECPublicKey): ByteArray = byteArrayOf(4) + fixed(key.w.affineX) + fixed(key.w.affineY)

    fun generate() = KeyPairGenerator.getInstance("EC").apply { initialize(spec) }.generateKeyPair()

    /** An unsigned integer as exactly 32 big-endian bytes. */
    fun fixed(value: BigInteger): ByteArray {
        val raw = value.toByteArray().dropWhile { it == 0.toByte() }.toByteArray()
        require(raw.size <= 32) { "coordinate too large" }
        return ByteArray(32 - raw.size) + raw
    }
}

internal val base64Url: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()

internal fun fromBase64Url(text: String): ByteArray = Base64.getUrlDecoder().decode(text.trimEnd('='))

/**
 * Message encryption for Web Push (RFC 8291, `aes128gcm` from RFC 8188): the payload is encrypted to the browser's
 * key ([uaPublic], `p256dh`) and authentication secret ([authSecret], `auth`), so the push service relays it unread.
 */
object WebPushCrypto {
    private const val RECORD_SIZE = 4096

    fun encrypt(
        payload: ByteArray,
        uaPublic: ByteArray,
        authSecret: ByteArray,
        random: SecureRandom = SecureRandom(),
    ): ByteArray {
        require(payload.size <= RECORD_SIZE - 17 - 1) { "a Web Push payload fits one record" }
        val ephemeral = P256.generate()
        val asPublic = P256.bytes(ephemeral.public as ECPublicKey)
        val secret =
            KeyAgreement
                .getInstance("ECDH")
                .apply {
                    init(ephemeral.private)
                    doPhase(P256.publicKey(uaPublic), true)
                }.generateSecret()
        val ikm = hkdf(salt = authSecret, ikm = secret, info = "WebPush: info\u0000".toByteArray() + uaPublic + asPublic, length = 32)
        val salt = ByteArray(16).also(random::nextBytes)
        val cek = hkdf(salt, ikm, "Content-Encoding: aes128gcm\u0000".toByteArray(), 16)
        val nonce = hkdf(salt, ikm, "Content-Encoding: nonce\u0000".toByteArray(), 12)
        val cipher =
            Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.ENCRYPT_MODE, SecretKeySpec(cek, "AES"), GCMParameterSpec(128, nonce))
            }
        // One record, so it is also the last: the delimiter is 0x02, with no padding after it.
        val ciphertext = cipher.doFinal(payload + byteArrayOf(2))
        return ByteBuffer
            .allocate(16 + 4 + 1 + asPublic.size + ciphertext.size)
            .put(salt)
            .putInt(RECORD_SIZE)
            .put(asPublic.size.toByte())
            .put(asPublic)
            .put(ciphertext)
            .array()
    }

    /** HKDF (RFC 5869) with SHA-256, for outputs of at most one block. */
    internal fun hkdf(
        salt: ByteArray,
        ikm: ByteArray,
        info: ByteArray,
        length: Int,
    ): ByteArray {
        require(length <= 32)
        val prk = hmac(salt, ikm)
        return hmac(prk, info + byteArrayOf(1)).copyOf(length)
    }

    private fun hmac(
        key: ByteArray,
        data: ByteArray,
    ): ByteArray = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)
}

/**
 * This server's identity to push services (VAPID, RFC 8292): a P-256 key pair, the public half given to browsers as the
 * `applicationServerKey`, the private half signing a short-lived token per push service.
 */
class Vapid(
    publicKey: String,
    privateKey: String,
    private val subject: String,
) {
    private val publicBytes = fromBase64Url(publicKey)
    private val private: ECPrivateKey = P256.privateKey(fromBase64Url(privateKey))

    /** The key browsers subscribe with, base64url as `PushManager.subscribe` takes it. */
    val applicationServerKey: String = base64Url.encodeToString(publicBytes)

    init {
        P256.publicKey(publicBytes)
        require(subject.startsWith("mailto:") || subject.startsWith("https://")) { "a VAPID subject is a mailto: or https: URL" }
    }

    /** The `Authorization` header for a push to [endpoint], valid for 12 hours. */
    fun authorization(
        endpoint: URI,
        now: Instant = Instant.now(),
    ): String {
        val header = base64Url.encodeToString("""{"typ":"JWT","alg":"ES256"}""".toByteArray())
        val audience = "${endpoint.scheme}://${endpoint.authority}"
        val exp = now.plusSeconds(12 * 3600).epochSecond
        val claims = base64Url.encodeToString("""{"aud":"$audience","exp":$exp,"sub":"$subject"}""".toByteArray())
        val signer = Signature.getInstance("SHA256withECDSAinP1363Format").apply { initSign(private) }
        signer.update("$header.$claims".toByteArray())
        val token = "$header.$claims.${base64Url.encodeToString(signer.sign())}"
        return "vapid t=$token, k=$applicationServerKey"
    }
}
