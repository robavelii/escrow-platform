package et.escrow.notify

import et.escrow.TestcontainersConfiguration
import et.escrow.escrow.EscrowService
import et.escrow.escrow.FeePayer
import et.escrow.escrow.NewAgreement
import et.escrow.escrow.Party
import et.escrow.identity.TestTokens
import et.escrow.shared.Money
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.SecureRandom
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Deal notifications end to end: a browser subscribes, a deal moves, the other party's browser is sent a message. */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "audit.anchors.enabled=false",
        "ledger.snapshots.enabled=false",
        "escrow.timers.enabled=false",
        "payments.inbox.enabled=false",
        "payments.payouts.enabled=false",
        "payments.resolver.enabled=false",
        "recon.enabled=false",
    ],
)
@Import(TestcontainersConfiguration::class, TestTokens.Configuration::class, DealNotificationsTest.Deliveries::class)
class DealNotificationsTest
    @Autowired
    constructor(
        @Value("\${local.server.port}") private val port: Int,
        private val escrows: EscrowService,
    ) {
        private val http = HttpClient.newHttpClient()
        private val json = JsonMapper()

        /** Captures what would be sent instead of calling a push service. */
        @TestConfiguration(proxyBeanMethods = false)
        class Deliveries {
            @Bean
            @Primary
            fun capturingDelivery() =
                PushDelivery {
                    subscription,
                    payload,
                    ->
                    SENT.add(subscription to String(payload)).let { PushResult.SENT }
                }
        }

        companion object {
            val SENT = CopyOnWriteArrayList<Pair<PushSubscription, String>>()
            private val vapid = P256.generate()

            @JvmStatic
            @DynamicPropertySource
            fun keys(registry: DynamicPropertyRegistry) {
                registry.add("push.vapid.public-key") { base64Url.encodeToString(P256.bytes(vapid.public as ECPublicKey)) }
                registry.add("push.vapid.private-key") { base64Url.encodeToString(P256.fixed((vapid.private as ECPrivateKey).s)) }
            }
        }

        private fun send(
            method: String,
            path: String,
            token: String,
            body: Any? = null,
        ): HttpResponse<String> {
            val request =
                HttpRequest
                    .newBuilder(URI("http://localhost:$port$path"))
                    .header("Authorization", "Bearer $token")
                    .header("Content-Type", "application/json")
                    .header("Idempotency-Key", UUID.randomUUID().toString())
                    .method(
                        method,
                        body?.let { HttpRequest.BodyPublishers.ofString(json.writeValueAsString(it)) }
                            ?: HttpRequest.BodyPublishers.noBody(),
                    )
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
        }

        private fun subscription(endpoint: String) =
            mapOf(
                "endpoint" to endpoint,
                "keys" to
                    mapOf(
                        "p256dh" to base64Url.encodeToString(P256.bytes(P256.generate().public as ECPublicKey)),
                        "auth" to base64Url.encodeToString(ByteArray(16).also(SecureRandom()::nextBytes)),
                    ),
                "language" to "en",
            )

        @Test
        fun `the party who did not act is told what changed, in a browser they subscribed`() {
            val buyer = TestTokens.customer()
            val seller = TestTokens.customer()
            assertTrue(json.readTree(send("GET", "/v1/push/key", buyer).body())["publicKey"].asString().isNotEmpty())

            val refused = send("PUT", "/v1/me/push-subscription", buyer, subscription("https://evil.example/collect"))
            assertEquals(422, refused.statusCode(), refused.body())
            val local = send("PUT", "/v1/me/push-subscription", buyer, subscription("https://169.254.169.254/latest"))
            assertEquals(422, local.statusCode(), "only the browsers' push services")

            val endpoint = "https://fcm.googleapis.com/fcm/send/${UUID.randomUUID()}"
            assertEquals(204, send("PUT", "/v1/me/push-subscription", buyer, subscription(endpoint)).statusCode())
            val buyerId = json.readTree(send("GET", "/v1/me", buyer).body())["userId"].asString()
            val sellerId = json.readTree(send("GET", "/v1/me", seller).body())["userId"].asString()

            val escrow =
                escrows.create(
                    NewAgreement(
                        buyerId = "user:$buyerId",
                        sellerId = "user:$sellerId",
                        amount = Money.parse("40.00"),
                        feeBasisPoints = 100,
                        feePayer = FeePayer.SELLER,
                        description = "Notified lamp",
                        deliveryDeadline = Instant.now().plus(3, ChronoUnit.DAYS),
                        inspectionHours = 48,
                        termsVersion = "test",
                        payoutDestination = "telebirr:0911111111",
                        refundDestination = "telebirr:0922222222",
                    ),
                    "user:$sellerId",
                )
            escrows.accept(escrow.id, Party.SELLER, "user:$sellerId")
            escrows.accept(escrow.id, Party.BUYER, "user:$buyerId")
            assertTrue(SENT.none { it.first.endpoint == endpoint }, "the buyer made the last move: nothing to tell them")

            escrows.cancel(escrow.id, "user:$sellerId")
            val deadline = System.currentTimeMillis() + 10_000
            while (SENT.none { it.first.endpoint == endpoint } && System.currentTimeMillis() < deadline) Thread.sleep(50)
            val message = json.readTree(SENT.single { it.first.endpoint == endpoint }.second)
            assertEquals("Notified lamp", message["title"].asString())
            assertEquals("The deal was cancelled.", message["body"].asString())
            assertEquals("/escrow/?id=${escrow.id}", message["url"].asString())

            assertEquals(
                204,
                send("DELETE", "/v1/me/push-subscription?endpoint=" + URLEncoder.encode(endpoint, Charsets.UTF_8), buyer).statusCode(),
            )
        }
    }
