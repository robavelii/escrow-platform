package et.escrow.ussdmanager.channel

import et.escrow.ussdmanager.api.ApiConfig
import et.escrow.ussdmanager.api.EnrolResult
import et.escrow.ussdmanager.api.Poll
import et.escrow.ussdmanager.api.RequestSigner
import et.escrow.ussdmanager.api.Ticket
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import org.json.JSONObject
import org.junit.After
import org.junit.Test
import java.time.Instant
import java.util.Base64
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DeviceApiTest {
    private val tls = TlsServer()

    @After
    fun stop() = tls.close()

    @Test
    fun `the client talks only to a server presenting a pinned key`() {
        tls.server.enqueue(MockResponse().setBody("""{"challengeId":"c1","nonce":"AAAA","expiresAt":"2026-10-13T12:05:00Z"}"""))
        assertEquals("c1", tls.api().enrolmentChallenge().id)

        val wrongPins = listOf("sha256/" + Base64.getEncoder().encodeToString(ByteArray(32) { 3 }), tls.backupPin)
        assertFailsWith<SSLPeerUnverifiedException> { tls.api(wrongPins).enrolmentChallenge() }
        assertEquals(1, tls.server.requestCount, "the pinned-out request never reached the server")
    }

    @Test
    fun `configuration must be HTTPS with a primary and a backup pin`() {
        val pin = "sha256/" + Base64.getEncoder().encodeToString(ByteArray(32))
        assertNull(ApiConfig.from("http://backend.example/", "$pin,$pin"))
        assertNull(ApiConfig.from("https://backend.example/", pin))
        assertNull(ApiConfig.from("", ""))
        assertEquals("backend.example", ApiConfig.from("https://backend.example/", "$pin, $pin")!!.baseUrl.host)
        assertFailsWith<IllegalArgumentException> { ApiConfig("https://backend.example/".toHttpUrl(), listOf("md5/x", pin)) }
    }

    @Test
    fun `enrolment sends the chain and code and reads the ticket or the failure`() {
        tls.server.enqueue(
            MockResponse().setResponseCode(201).setBody("""{"deviceId":"d1","ticket":"t1","ticketExpiresAt":"2026-10-13T12:15:00Z"}"""),
        )
        val enrolled =
            assertIs<EnrolResult.Enrolled>(tls.api().enrol("c1", listOf(byteArrayOf(1, 2), byteArrayOf(3)), "Pixel 7a", "code-1"))
        assertEquals("d1", enrolled.deviceId)
        assertEquals(Ticket("t1", Instant.parse("2026-10-13T12:15:00Z")), enrolled.ticket)
        val request = tls.server.takeRequest()
        assertEquals("/device/v1/enrolment", request.path)
        val body = JSONObject(request.body.readUtf8())
        assertEquals(listOf("AQI", "Aw"), (0 until 2).map { body.getJSONArray("chain").getString(it) })
        assertEquals("code-1", body.getString("enrolmentCode"))
        assertNull(request.getHeader("X-Device-Signature"), "enrolment is unsigned: there is no key yet")

        tls.server.enqueue(
            MockResponse()
                .setResponseCode(
                    403,
                ).setBody("""{"type":"urn:escrow:problem:attestation-failed","failure":"BOOTLOADER_UNLOCKED"}"""),
        )
        assertEquals(EnrolResult.AttestationFailed("BOOTLOADER_UNLOCKED"), tls.api().enrol("c2", emptyList(), "x", "y"))
        tls.server.enqueue(MockResponse().setResponseCode(409).setBody("""{"type":"urn:escrow:problem:challenge"}"""))
        assertEquals(EnrolResult.Refused("urn:escrow:problem:challenge"), tls.api().enrol("c3", emptyList(), "x", "y"))
    }

    @Test
    fun `signed requests carry the device headers and the ticket`() {
        val key = TestDeviceKey()
        val signer = RequestSigner("d1", key)
        tls.server.enqueue(MockResponse().setResponseCode(204))
        assertEquals(Poll.Empty, tls.api().nextCommand(signer, Ticket("secret-ticket", Instant.now().plusSeconds(600))))
        val request = tls.server.takeRequest()
        assertEquals("Ticket secret-ticket", request.getHeader("Authorization"))
        val canonical =
            RequestSigner.canonical(
                "GET",
                "/device/v1/commands/next",
                request.getHeader("X-Device-Timestamp")!!,
                request.getHeader("X-Device-Nonce")!!,
                ByteArray(0),
            )
        assertTrue(verifies(key.keys.public, canonical.toByteArray(), RequestSigner.unb64(request.getHeader("X-Device-Signature")!!)))
        assertTrue("secret-ticket" !in Ticket("secret-ticket", Instant.now()).toString())

        tls.server.enqueue(MockResponse().setResponseCode(401).setBody("""{"type":"urn:escrow:problem:ticket-required"}"""))
        assertEquals(Poll.TicketRequired, tls.api().nextCommand(signer, Ticket("t", Instant.now())))
    }
}
