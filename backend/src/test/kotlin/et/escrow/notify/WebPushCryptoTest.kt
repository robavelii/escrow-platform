package et.escrow.notify

import java.net.URI
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class WebPushCryptoTest {
    /** What a browser does with a message (RFC 8291 §3.4, read from the receiving side). */
    private fun decrypt(
        body: ByteArray,
        uaPrivate: ECPrivateKey,
        uaPublic: ByteArray,
        auth: ByteArray,
    ): ByteArray {
        val buffer = ByteBuffer.wrap(body)
        val salt = ByteArray(16).also(buffer::get)
        assertEquals(4096, buffer.int)
        val asPublic = ByteArray(buffer.get().toInt()).also(buffer::get)
        val ciphertext = ByteArray(buffer.remaining()).also(buffer::get)
        val secret =
            KeyAgreement
                .getInstance("ECDH")
                .apply {
                    init(uaPrivate)
                    doPhase(P256.publicKey(asPublic), true)
                }.generateSecret()
        val ikm = WebPushCrypto.hkdf(auth, secret, "WebPush: info\u0000".toByteArray() + uaPublic + asPublic, 32)
        val cek = WebPushCrypto.hkdf(salt, ikm, "Content-Encoding: aes128gcm\u0000".toByteArray(), 16)
        val nonce = WebPushCrypto.hkdf(salt, ikm, "Content-Encoding: nonce\u0000".toByteArray(), 12)
        val plain =
            Cipher
                .getInstance("AES/GCM/NoPadding")
                .apply {
                    init(Cipher.DECRYPT_MODE, SecretKeySpec(cek, "AES"), GCMParameterSpec(128, nonce))
                }.doFinal(ciphertext)
        assertEquals(2.toByte(), plain.last(), "a single record ends with the last-record delimiter")
        return plain.copyOf(plain.size - 1)
    }

    @Test
    fun `a message decrypts with the browser's keys, and only with them`() {
        val browser = P256.generate()
        val uaPublic = P256.bytes(browser.public as ECPublicKey)
        val auth = ByteArray(16).also(SecureRandom()::nextBytes)
        val payload = """{"title":"Charger","body":"The money is held. Deliver the item."}""".toByteArray()

        val body = WebPushCrypto.encrypt(payload, uaPublic, auth)
        assertContentEquals(payload, decrypt(body, browser.private as ECPrivateKey, uaPublic, auth))
        assertTrue(!String(body, Charsets.ISO_8859_1).contains("Deliver"), "the push service sees ciphertext only")

        val stranger = P256.generate()
        assertFailsWith<Exception> { decrypt(body, stranger.private as ECPrivateKey, uaPublic, auth) }
        assertFailsWith<Exception> { decrypt(body, browser.private as ECPrivateKey, uaPublic, ByteArray(16)) }
    }

    @Test
    fun `the VAPID token names the push service and verifies with the public key`() {
        val keys = P256.generate()
        val public = base64Url.encodeToString(P256.bytes(keys.public as ECPublicKey))
        val private = base64Url.encodeToString(P256.fixed((keys.private as ECPrivateKey).s))
        val vapid = Vapid(public, private, "mailto:ops@example.et")

        val header = vapid.authorization(URI("https://fcm.googleapis.com/fcm/send/abc"))
        val token = header.substringAfter("t=").substringBefore(",")
        assertTrue(header.endsWith("k=$public"))
        val (head, claims, signature) = token.split(".")
        val decoded = String(Base64.getUrlDecoder().decode(claims))
        assertTrue(decoded.contains("\"aud\":\"https://fcm.googleapis.com\""), decoded)
        assertTrue(decoded.contains("\"sub\":\"mailto:ops@example.et\""), decoded)
        val verifier = Signature.getInstance("SHA256withECDSAinP1363Format").apply { initVerify(keys.public) }
        verifier.update("$head.$claims".toByteArray())
        assertTrue(verifier.verify(Base64.getUrlDecoder().decode(signature)))
        assertFailsWith<IllegalArgumentException> { Vapid(public, private, "ops@example.et") }
    }
}
