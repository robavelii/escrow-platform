package et.escrow.api

import et.escrow.TestcontainersConfiguration
import et.escrow.devices.DeviceRequests
import et.escrow.devices.DeviceStatus
import et.escrow.devices.Devices
import et.escrow.devices.DevicesTest
import et.escrow.devices.EnrolmentCodes
import et.escrow.devices.TestAttestation
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.KeyPair
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "audit.anchors.enabled=false",
        "ledger.snapshots.enabled=false",
        "escrow.timers.enabled=false",
        "payments.payouts.enabled=false",
        "payments.resolver.enabled=false",
        "payments.inbox.enabled=false",
        "payments.deposit-claims.enabled=false",
        "recon.enabled=false",
        "payments.telebirr.wallet-id=device-api-test",
        "devices.attestation.status-refresh.enabled=false",
        "devices.attestation.signing-cert-sha256=ABABABABABABABABABABABABABABABABABABABABABABABABABABABABABABABAB",
        "devices.attestation.min-os-patch-level=2026-01",
        "devices.requests.per-device-per-minute=40",
        "devices.requests.enrolment-per-minute=200",
    ],
)
@Import(TestcontainersConfiguration::class, DevicesTest.TestPki::class)
class DeviceApiTest
    @Autowired
    constructor(
        @Value("\${local.server.port}") private val port: Int,
        private val codes: EnrolmentCodes,
        private val devices: Devices,
        private val jdbc: JdbcClient,
    ) {
        private val http = HttpClient.newHttpClient()
        private val json = JsonMapper()
        private val random = SecureRandom()
        private val b64 = Base64.getUrlEncoder().withoutPadding()

        private class Phone(
            val id: String,
            val keys: KeyPair,
        )

        private fun code() = codes.issue("user:operator-${UUID.randomUUID()}").code

        private fun send(
            method: String,
            path: String,
            body: String = "",
            headers: Map<String, String> = emptyMap(),
        ): HttpResponse<String> {
            val builder = HttpRequest.newBuilder(URI.create("http://localhost:$port$path")).header("Content-Type", "application/json")
            headers.forEach { (k, v) -> builder.header(k, v) }
            builder.method(method, if (body.isEmpty()) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofString(body))
            return http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        }

        /** The headers the app's RequestSigner sends; each part can be overridden to forge a request. */
        private fun signed(
            phone: Phone,
            method: String,
            path: String,
            body: String,
            timestamp: Long = System.currentTimeMillis(),
            nonce: String = b64.encodeToString(ByteArray(16).also(random::nextBytes)),
            key: KeyPair = phone.keys,
            signedPath: String = path,
            signedBody: String = body,
        ): Map<String, String> {
            val canonical = DeviceRequests.canonical(method, signedPath, timestamp.toString(), nonce, signedBody.toByteArray())
            return mapOf(
                "X-Device-Id" to phone.id,
                "X-Device-Timestamp" to timestamp.toString(),
                "X-Device-Nonce" to nonce,
                "X-Device-Signature" to b64.encodeToString(TestAttestation.sign(key.private, canonical.toByteArray())),
            )
        }

        private fun signedPost(
            phone: Phone,
            path: String,
            body: String,
        ) = send("POST", path, body, signed(phone, "POST", path, body))

        private fun read(response: HttpResponse<String>): JsonNode = json.readTree(response.body())

        private fun problemType(response: HttpResponse<String>) = read(response)["type"].asString()

        private fun enrol(enrolmentCode: String = code()): Phone {
            val challenge = read(send("POST", "/device/v1/enrolment/challenge"))
            val keys = TestAttestation.ecKeys()
            val nonce = Base64.getUrlDecoder().decode(challenge["nonce"].asString())
            val chain = DevicesTest.PKI.encoded(TestAttestation.Options(nonce, leaf = keys)).map(b64::encodeToString)
            val body =
                json.writeValueAsString(
                    mapOf(
                        "challengeId" to challenge["challengeId"].asString(),
                        "chain" to chain,
                        "label" to "Pixel",
                        "enrolmentCode" to enrolmentCode,
                    ),
                )
            val response = send("POST", "/device/v1/enrolment", body)
            assertEquals(201, response.statusCode(), response.body())
            return Phone(read(response)["deviceId"].asString(), keys)
        }

        private fun smsBody(at: Instant = Instant.now()): String {
            val time = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss").format(at.atOffset(ZoneOffset.ofHours(3)))
            val txn =
                "D" +
                    UUID
                        .randomUUID()
                        .toString()
                        .filter(Char::isLetterOrDigit)
                        .uppercase()
                        .take(9)
            return "Dear Tewodros \nYou have received ETB 2,206.02 from Bereket Girma(2519****9571)  on $time. " +
                "Your transaction number is $txn. Your current E-Money Account balance is ETB 4,624.92.\n" +
                "Thank you for using telebirr\nEthio telecom"
        }

        private fun smsEvent(
            body: String,
            dedupeKey: String = "whatever-the-phone-says",
        ) = json.writeValueAsString(
            mapOf(
                "dedupeKey" to dedupeKey,
                "sender" to "127",
                "receivedAt" to Instant.now().toString(),
                "body" to body,
                "source" to "BROADCAST",
            ),
        )

        @Test
        @Tag("security")
        fun `a phone enrols only with a fresh one-time code from an operator`() {
            val code = code()
            val phone = enrol(code)
            val issuedBy =
                jdbc
                    .sql("SELECT issued_by FROM enrolment_codes WHERE device_id = :d")
                    .param("d", UUID.fromString(phone.id))
                    .query(String::class.java)
                    .single()
            assertTrue(issuedBy.startsWith("user:operator-"))

            for (bad in listOf(code, "0000-0000-0000", "")) {
                val challenge = read(send("POST", "/device/v1/enrolment/challenge"))
                val nonce = Base64.getUrlDecoder().decode(challenge["nonce"].asString())
                val chain = DevicesTest.PKI.encoded(TestAttestation.Options(nonce)).map(b64::encodeToString)
                val body =
                    json.writeValueAsString(
                        mapOf(
                            "challengeId" to challenge["challengeId"].asString(),
                            "chain" to chain,
                            "label" to "x",
                            "enrolmentCode" to bad,
                        ),
                    )
                val response = send("POST", "/device/v1/enrolment", body)
                assertEquals(403, response.statusCode(), bad)
                assertEquals("urn:escrow:problem:enrolment-code", problemType(response))
            }
        }

        @Test
        @Tag("security")
        fun `every forged, stale or replayed request is refused`() {
            val phone = enrol()
            val path = "/device/v1/events/balance"
            val body = json.writeValueAsString(mapOf("balance" to "0.00", "observedAt" to Instant.now().toString(), "source" to "USSD"))
            val stranger = Phone(UUID.randomUUID().toString(), TestAttestation.ecKeys())
            val forged =
                mapOf(
                    "no signature headers" to emptyMap(),
                    "an unknown device" to signed(stranger, "POST", path, body),
                    "another key" to signed(phone, "POST", path, body, key = TestAttestation.ecKeys()),
                    "a timestamp 61 s old" to signed(phone, "POST", path, body, timestamp = System.currentTimeMillis() - 61_000),
                    "a timestamp 61 s ahead" to signed(phone, "POST", path, body, timestamp = System.currentTimeMillis() + 61_000),
                    "a signature for another path" to signed(phone, "POST", path, body, signedPath = "/device/v1/events/sms"),
                    "a signature for another body" to signed(phone, "POST", path, body, signedBody = body.replace("0.00", "9.99")),
                    "a malformed nonce" to signed(phone, "POST", path, body, nonce = "short"),
                )
            for ((case, headers) in forged) {
                val response = send("POST", path, body, headers)
                assertEquals(401, response.statusCode(), case)
                assertEquals("urn:escrow:problem:request-signature", problemType(response), case)
            }

            val once = signed(phone, "POST", path, body)
            assertEquals(200, send("POST", path, body, once).statusCode())
            val replay = send("POST", path, body, once)
            assertEquals(401, replay.statusCode(), "the same nonce twice is a replay")
        }

        @Test
        @Tag("security")
        fun `no spelling of a device path reaches an endpoint unauthenticated`() {
            val body = smsEvent(smsBody())
            val variants =
                listOf(
                    "//device/v1/events/sms",
                    "/device//v1/events/sms",
                    "/device/v1//events/sms",
                    "/device/v1/%65vents/sms",
                    "/device/v1/events;x=1/sms",
                    "/device/v1/events/sms;jsessionid=1",
                    "/%64evice/v1/events/sms",
                    "/device/v1/./events/sms",
                    "/device/v1/enrolment/../events/sms",
                )
            for (path in variants) {
                val status = send("POST", path, body).statusCode()
                assertTrue(status in setOf(400, 401, 404), "$path answered $status")
            }
        }

        @Test
        fun `a phone re-attests with a signed request and gets a fresh ticket`() {
            val phone = enrol()
            val challenge = read(signedPost(phone, "/device/v1/attestation/challenge", ""))
            val nonce = Base64.getUrlDecoder().decode(challenge["nonce"].asString())
            val body =
                json.writeValueAsString(
                    mapOf(
                        "challengeId" to challenge["challengeId"].asString(),
                        "chain" to DevicesTest.PKI.encoded(TestAttestation.Options(nonce)).map(b64::encodeToString),
                        "nonceSignature" to b64.encodeToString(TestAttestation.sign(phone.keys.private, nonce)),
                    ),
                )
            val response = signedPost(phone, "/device/v1/attestation", body)
            assertEquals(200, response.statusCode(), response.body())
            assertTrue(read(response)["ticket"].asString().length > 20)
        }

        @Test
        @Tag("security")
        fun `a reported integrity failure quarantines the phone, whose events are then refused`() {
            val phone = enrol()
            assertEquals(204, signedPost(phone, "/device/v1/events/integrity-failed", """{"reason":"root detected"}""").statusCode())
            assertEquals(DeviceStatus.QUARANTINED, devices.find(UUID.fromString(phone.id))?.status)
            val sms = signedPost(phone, "/device/v1/events/sms", smsEvent(smsBody()))
            assertEquals(423, sms.statusCode())
        }

        @Test
        fun `an SMS is stored once under the backend's own key, and its balance becomes a reading`() {
            val phone = enrol()
            val body = smsBody()
            val first = signedPost(phone, "/device/v1/events/sms", smsEvent(body, dedupeKey = "phone-key-1"))
            assertEquals(202, first.statusCode(), first.body())
            assertEquals("ACCEPTED", read(first)["status"].asString())
            val again = signedPost(phone, "/device/v1/events/sms", smsEvent(body, dedupeKey = "phone-key-2"))
            assertEquals("DUPLICATE", read(again)["status"].asString(), "deduplicated on the transaction id, not the phone's key")

            val txn = Regex("transaction number is (\\w{10})").find(body)!!.groupValues[1]
            val stored =
                jdbc
                    .sql("SELECT event_type FROM event_inbox WHERE source = :s AND dedupe_key = :k")
                    .param("s", "device:${phone.id}")
                    .param("k", txn)
                    .query(String::class.java)
                    .single()
            assertEquals("telebirr.sms.credit", stored)
            val reading =
                jdbc
                    .sql("SELECT balance, source FROM wallet_balance_observations WHERE observed_by = :by")
                    .param("by", "device:${phone.id}")
                    .query { rs, _ -> rs.getLong(1) to rs.getString(2) }
                    .list()
            assertEquals(listOf(462492L to "DEVICE_SMS"), reading)

            val promo = signedPost(phone, "/device/v1/events/sms", smsEvent("Dear customer, win a prize with telebirr!"))
            assertEquals("IGNORED", read(promo)["status"].asString())
            val old = signedPost(phone, "/device/v1/events/sms", smsEvent(smsBody(at = Instant.now().minusSeconds(7200))))
            assertEquals("ACCEPTED", read(old)["status"].asString())
            assertEquals(
                1,
                jdbc
                    .sql(
                        "SELECT count(*) FROM wallet_balance_observations WHERE observed_by = :by",
                    ).param("by", "device:${phone.id}")
                    .query(Long::class.java)
                    .single(),
                "an SMS dated 2 h before it arrived is no reading",
            )
        }

        @Test
        fun `a balance reading is reconciled, and an unusable one is refused`() {
            val phone = enrol()
            val ok =
                signedPost(phone, "/device/v1/events/balance", """{"balance":"0.00","observedAt":"${Instant.now()}","source":"USSD"}""")
            assertEquals(200, ok.statusCode(), ok.body())
            assertEquals("MATCHED", read(ok)["status"].asString())
            assertEquals(
                400,
                signedPost(
                    phone,
                    "/device/v1/events/balance",
                    """{"balance":"0.00","observedAt":"${Instant.now()}","source":"GUESS"}""",
                ).statusCode(),
            )
            val stale =
                signedPost(
                    phone,
                    "/device/v1/events/balance",
                    """{"balance":"0.00","observedAt":"${Instant.now().minusSeconds(3600)}","source":"USSD"}""",
                )
            assertEquals(422, stale.statusCode())
        }

        @Test
        @Tag("security")
        fun `device routes are rate limited per device and outside the idempotency filter`() {
            val phone = enrol()
            val path = "/device/v1/events/sms"
            val statuses = (1..41).map { signedPost(phone, path, smsEvent("not a telebirr message $it")).statusCode() }
            assertEquals(List(40) { 202 }, statuses.take(40), "no Idempotency-Key needed: devices are not in the shared anonymous scope")
            assertEquals(429, statuses.last())
            assertNotEquals(429, signedPost(enrol(), path, smsEvent("another phone")).statusCode(), "the limit is per device")
        }
    }
