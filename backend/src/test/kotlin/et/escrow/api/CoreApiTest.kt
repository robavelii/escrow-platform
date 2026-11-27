package et.escrow.api

import et.escrow.TestcontainersConfiguration
import et.escrow.escrow.EscrowService
import et.escrow.identity.TestTokens
import et.escrow.shared.Money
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
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** core-api v1 end to end (roadmap 4.3): two customers, an offer, and an escrow from acceptance to release. */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "audit.anchors.enabled=false",
        "ledger.snapshots.enabled=false",
        "escrow.timers.enabled=false",
        "payments.inbox.enabled=false",
        "payments.payouts.enabled=false",
        "payments.resolver.enabled=false",
        "payments.deposit-claims.enabled=false",
        "payments.device-deposits.enabled=false",
        "payments.payout-verification.enabled=false",
        "payments.telebirr.wallet-id=coreapi",
        "payments.telebirr.wallet-msisdn=251900000002",
        "payments.telebirr.wallet-name=Escrow Wallet",
        "recon.enabled=false",
        "api.rate-limits.per-user-per-minute=10000",
        "api.rate-limits.per-address-per-minute=10000",
    ],
)
@Import(TestcontainersConfiguration::class, TestTokens.Configuration::class)
class CoreApiTest
    @Autowired
    constructor(
        @Value("\${local.server.port}") private val port: Int,
        private val escrows: EscrowService,
        private val jdbc: JdbcClient,
    ) {
        private val http = HttpClient.newHttpClient()
        private val json = JsonMapper()

        /** A customer: a token, and their id once they have called the API. */
        private inner class Customer(
            phoneNumber: String? = null,
            telegramId: Long? = null,
            name: String? = null,
        ) {
            val token = TestTokens.customer(phoneNumber = phoneNumber, telegramId = telegramId, name = name)
            val phone = "09" + (1..8).map { Random.nextInt(10) }.joinToString("")
            val id: String by lazy { body(get("/v1/me"))["userId"].asString() }

            fun get(path: String) = send("GET", path)

            fun post(
                path: String,
                body: Any? = null,
                key: String? = UUID.randomUUID().toString(),
            ) = send("POST", path, body, key)

            fun put(
                path: String,
                body: Any,
            ) = send("PUT", path, body, UUID.randomUUID().toString())

            private fun send(
                method: String,
                path: String,
                body: Any? = null,
                key: String? = null,
            ): HttpResponse<String> {
                val request =
                    HttpRequest
                        .newBuilder(URI("http://localhost:$port$path"))
                        .header("Authorization", "Bearer $token")
                        .header("Content-Type", "application/json")
                        .method(
                            method,
                            if (body ==
                                null
                            ) {
                                HttpRequest.BodyPublishers.noBody()
                            } else {
                                HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))
                            },
                        )
                key?.let { request.header("Idempotency-Key", it) }
                return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
            }
        }

        private fun body(response: HttpResponse<String>): JsonNode = json.readTree(response.body())

        private fun problem(response: HttpResponse<String>) = body(response)["type"].asString().removePrefix("urn:escrow:problem:")

        private fun actions(escrow: JsonNode) = buildList { escrow["actions"].forEach { add(it.asString()) } }

        private fun offer(
            creator: Customer,
            role: String = "SELLER",
            amount: String = "500000",
            feePayer: String = "SELLER",
        ) = creator.post(
            "/v1/offers",
            mapOf(
                "role" to role,
                "amount" to mapOf("minor" to amount, "currency" to "ETB"),
                "feePayer" to feePayer,
                "description" to "Used Samsung A54, 128 GB",
                "deliveryDeadline" to Instant.now().plus(3, ChronoUnit.DAYS).toString(),
                "inspectionHours" to 48,
                "destination" to "telebirr:${creator.phone}",
            ),
        )

        /** An escrow the seller offered and the buyer claimed and accepted: waiting for the deposit. */
        private fun awaitingDeposit(
            seller: Customer,
            buyer: Customer,
        ): String {
            val code = body(offer(seller))["inviteCode"].asString()
            val escrow = body(buyer.post("/v1/offers/claim", mapOf("inviteCode" to code, "destination" to "telebirr:${buyer.phone}")))
            val id = escrow["id"].asString()
            assertEquals(200, buyer.post("/v1/escrows/$id/accept").statusCode())
            return id
        }

        @Test
        fun `each side sees the other's name and masked number, and when the deposit is due`() {
            val sellerNumber = "+2519" + (1..8).map { Random.nextInt(10) }.joinToString("")
            val seller = Customer(phoneNumber = sellerNumber)
            val buyer = Customer(phoneNumber = "+2519" + (1..8).map { Random.nextInt(10) }.joinToString(""))
            seller.put("/v1/me/profile", mapOf("displayName" to "Hana M."))
            val id = awaitingDeposit(seller, buyer)

            val seen = body(buyer.get("/v1/escrows/$id"))
            assertEquals("Hana M.", seen["counterparty"]["name"].asString())
            assertEquals("09•• ••" + sellerNumber.takeLast(4), seen["counterparty"]["phone"].asString())
            val due = Instant.parse(seen["paymentDeadline"].asString())
            assertTrue(
                due.isAfter(Instant.now().plus(23, ChronoUnit.HOURS)) && due.isBefore(Instant.now().plus(25, ChronoUnit.HOURS)),
                due.toString(),
            )
            assertNull(seen["inspectionEndsAt"], "not delivered yet")
            assertNull(body(seller.get("/v1/escrows/$id"))["counterparty"]["name"], "the buyer chose no name")
            assertEquals(seen["counterparty"], body(buyer.get("/v1/escrows"))["items"].first { it["id"].asString() == id }["counterparty"])
        }

        @Test
        fun `a Telegram customer has no number, and the other side sees their Telegram name until they choose one`() {
            val telegramId = Random.nextLong(100_000_000, 999_999_999)
            val seller = Customer(telegramId = telegramId, name = "  Abebe   Kebede ")
            val buyer = Customer(phoneNumber = "+2519" + (1..8).map { Random.nextInt(10) }.joinToString(""))
            val me = body(seller.get("/v1/me"))
            assertNull(me["phoneNumber"], "no number: they signed in with Telegram")
            val id = awaitingDeposit(seller, buyer)

            val seen = body(buyer.get("/v1/escrows/$id"))["counterparty"]
            assertEquals("Abebe Kebede", seen["name"].asString(), "their Telegram name, tidied")
            assertNull(seen["phone"])
            seller.put("/v1/me/profile", mapOf("displayName" to "Abe K."))
            assertEquals("Abe K.", body(buyer.get("/v1/escrows/$id"))["counterparty"]["name"].asString(), "a chosen name wins")
            val impostor = Customer(telegramId = telegramId + 1, name = "Escrow Support ✅")
            val second = awaitingDeposit(impostor, buyer)
            assertNull(
                body(buyer.get("/v1/escrows/$second"))["counterparty"]["name"],
                "a Telegram name that is not a person's name is not shown",
            )
            assertEquals(
                telegramId,
                jdbc
                    .sql(
                        "SELECT telegram_id FROM user_profiles WHERE user_id = :id",
                    ).param("id", UUID.fromString(seller.id))
                    .query(Long::class.java)
                    .single(),
                "kept for the bot",
            )
        }

        @Test
        fun `a customer sees the number they signed in with, and chooses the name others see`() {
            val e164 = "+2519" + (1..8).map { Random.nextInt(10) }.joinToString("")
            val customer = Customer(phoneNumber = e164)
            val me = body(customer.get("/v1/me"))
            assertEquals(e164, me["phoneNumber"].asString())
            assertNull(me["displayName"])

            val named = customer.put("/v1/me/profile", mapOf("displayName" to "  Hana   M. "))
            assertEquals(200, named.statusCode(), named.body())
            assertEquals("Hana M.", body(named)["displayName"].asString(), "trimmed, inner spaces collapsed")
            assertEquals("Hana M.", body(customer.get("/v1/me"))["displayName"].asString())
            assertEquals("ሐና መ.", body(customer.put("/v1/me/profile", mapOf("displayName" to "ሐና መ.")))["displayName"].asString())

            val refused = customer.put("/v1/me/profile", mapOf("displayName" to "<b>Hana</b>"))
            assertEquals(422, refused.statusCode())
            assertEquals("invalid-name", problem(refused))
            assertNull(body(customer.put("/v1/me/profile", emptyMap<String, Any>()))["displayName"], "no name: removed")
        }

        @Test
        fun `an offer becomes an escrow that runs from acceptance to release`() {
            val seller = Customer()
            val buyer = Customer()

            val created = offer(seller)
            assertEquals(201, created.statusCode(), created.body())
            val code = body(created)["inviteCode"].asString()
            assertEquals("OPEN", body(created)["offer"]["status"].asString())

            val claimed =
                buyer.post(
                    "/v1/offers/claim",
                    mapOf("inviteCode" to code.lowercase(), "destination" to "telebirr:${buyer.phone}"),
                )
            assertEquals(201, claimed.statusCode(), claimed.body())
            val escrow = body(claimed)
            val id = escrow["id"].asString()
            assertEquals("DRAFT", escrow["state"].asString())
            assertEquals("BUYER", escrow["role"].asString())
            assertEquals(seller.id, escrow["counterpartyId"].asString())
            assertEquals(true, escrow["acceptedByCounterparty"].asBoolean(), "the creator accepted their own terms")
            assertEquals(listOf("ACCEPT", "CANCEL"), actions(escrow))
            assertEquals("500000", escrow["amount"]["minor"].asString())
            assertEquals("5000", escrow["fee"]["minor"].asString())
            assertEquals("500000", escrow["deposit"]["minor"].asString())
            assertEquals("495000", escrow["sellerReceives"]["minor"].asString())
            assertEquals("Used Samsung A54, 128 GB", escrow["description"].asString())
            assertEquals(id, body(seller.get("/v1/offers"))["items"][0]["escrowId"].asString())

            val accepted = body(buyer.post("/v1/escrows/$id/accept"))
            assertEquals("AWAITING_DEPOSIT", accepted["state"].asString())
            assertEquals(listOf("FUND", "CANCEL"), actions(accepted))

            // How the buyer pays: by reference, or from their phone with a unique amount.
            val funding = body(buyer.get("/v1/escrows/$id/funding"))
            assertEquals("500000", funding["deposit"]["minor"].asString())
            assertEquals("0900000002", funding["wallet"]["number"].asString())
            assertEquals(buyer.phone, funding["device"]["from"].asString())
            assertTrue(funding["device"]["amount"]["minor"].asString().toLong() in 499901..499999)
            assertEquals("wrong-party", problem(seller.get("/v1/escrows/$id/funding")))

            val reference =
                "DE" +
                    UUID
                        .randomUUID()
                        .toString()
                        .filter(Char::isLetterOrDigit)
                        .uppercase()
                        .take(8)
            val claim = buyer.post("/v1/escrows/$id/deposit-claims", mapOf("reference" to "Your transaction number is $reference. Thanks"))
            assertEquals(202, claim.statusCode(), claim.body())
            assertEquals("PENDING", body(claim)["status"].asString())
            assertEquals(409, buyer.post("/v1/escrows/$id/deposit-claims", mapOf("reference" to reference)).statusCode())
            assertEquals(1, body(seller.get("/v1/escrows/$id/deposit-claims"))["items"].size())

            // The platform confirms the deposit (the matcher, in production).
            escrows.confirmDeposit(UUID.fromString(id), "telebirr:coreapi", reference, Money.parse("5000.00"), "system:deposit-claims")
            assertEquals(listOf("MARK_DELIVERED", "OPEN_DISPUTE"), actions(body(seller.get("/v1/escrows/$id"))))
            assertEquals(listOf("CONFIRM_RECEIPT", "OPEN_DISPUTE"), actions(body(buyer.get("/v1/escrows/$id"))))

            assertEquals("wrong-party", problem(buyer.post("/v1/escrows/$id/delivered")))
            assertEquals("DELIVERED", body(seller.post("/v1/escrows/$id/delivered"))["state"].asString())
            assertEquals("RELEASE_PENDING", body(buyer.post("/v1/escrows/$id/confirm"))["state"].asString())
            assertEquals("illegal-transition", problem(buyer.post("/v1/escrows/$id/confirm")))

            val history = buildList { body(buyer.get("/v1/escrows/$id/history"))["items"].forEach { add(it) } }
            val steps = history.map { it["event"].asString() to it["by"].asString() }
            assertEquals("CREATED" to "COUNTERPARTY", steps.first())
            assertTrue("BOTH_ACCEPTED" to "YOU" in steps)
            assertTrue("DEPOSIT_CONFIRMED" to "PLATFORM" in steps)
            assertTrue("DELIVERED" to "COUNTERPARTY" in steps)
            assertEquals("RECEIPT_CONFIRMED" to "YOU", steps.last())
            assertEquals("RELEASE_PENDING", history.last()["state"].asString())
        }

        @Test
        @Tag("security")
        fun `a customer only ever sees and acts on their own escrows`() {
            val seller = Customer()
            val buyer = Customer()
            val stranger = Customer()
            val id = awaitingDeposit(seller, buyer)

            assertEquals(1, body(buyer.get("/v1/escrows"))["items"].size())
            assertEquals(0, body(stranger.get("/v1/escrows"))["items"].size())
            for (response in listOf(
                stranger.get("/v1/escrows/$id"),
                stranger.get("/v1/escrows/$id/history"),
                stranger.get("/v1/escrows/$id/funding"),
                stranger.get("/v1/escrows/$id/deposit-claims"),
                stranger.post("/v1/escrows/$id/cancel"),
                stranger.post("/v1/escrows/$id/accept"),
                stranger.post("/v1/escrows/$id/disputes", mapOf("reason" to "mine now")),
                stranger.post("/v1/escrows/$id/deposit-claims", mapOf("reference" to "DE12ABC345")),
                stranger.get("/v1/escrows/${UUID.randomUUID()}"),
            )) {
                assertEquals(404, response.statusCode(), response.body())
                assertEquals("not-found", problem(response), "someone else's escrow looks like none at all")
            }
            assertEquals("AWAITING_DEPOSIT", body(buyer.get("/v1/escrows/$id"))["state"].asString(), "nothing the stranger did took effect")
        }

        @Test
        fun `offers are claimed once, by someone else, while open`() {
            val seller = Customer()
            val code = body(offer(seller))["inviteCode"].asString()
            val self = seller.post("/v1/offers/claim", mapOf("inviteCode" to code, "destination" to "telebirr:${seller.phone}"))
            assertEquals(404, self.statusCode())
            assertEquals("offer-unavailable", problem(self), "nobody escrows with themselves")

            val buyer = Customer()
            assertEquals(
                201,
                buyer.post("/v1/offers/claim", mapOf("inviteCode" to code, "destination" to "telebirr:${buyer.phone}")).statusCode(),
            )
            val again = Customer().post("/v1/offers/claim", mapOf("inviteCode" to code, "destination" to "telebirr:0911111111"))
            assertEquals("offer-unavailable", problem(again))
            assertEquals(
                "offer-unavailable",
                problem(
                    buyer.post(
                        "/v1/offers/claim",
                        mapOf(
                            "inviteCode" to "AAAAA-BBBBB",
                            "destination" to "telebirr:${buyer.phone}",
                        ),
                    ),
                ),
            )

            val withdrawn = body(offer(seller))
            val offerId = withdrawn["offer"]["id"].asString()
            assertEquals(404, buyer.post("/v1/offers/$offerId/withdraw").statusCode(), "only its creator withdraws it")
            assertEquals("WITHDRAWN", body(seller.post("/v1/offers/$offerId/withdraw"))["status"].asString())
            assertEquals(
                "offer-unavailable",
                problem(
                    buyer.post(
                        "/v1/offers/claim",
                        mapOf(
                            "inviteCode" to withdrawn["inviteCode"].asString(),
                            "destination" to "telebirr:${buyer.phone}",
                        ),
                    ),
                ),
            )
            assertEquals("offer-closed", problem(seller.post("/v1/offers/$offerId/withdraw")))
        }

        @Test
        fun `terms are checked, and a buyer can make the offer too`() {
            val buyer = Customer()
            assertEquals("invalid-terms", problem(offer(buyer, amount = "0")))
            assertEquals("limit-exceeded", problem(offer(buyer, amount = "999999999")))
            assertEquals(400, buyer.post("/v1/offers", mapOf("role" to "SELLER")).statusCode())
            assertEquals(400, buyer.post("/v1/offers", mapOf("role" to "NOBODY")).statusCode())

            val created = offer(buyer, role = "BUYER", feePayer = "BUYER")
            assertEquals(201, created.statusCode())
            val seller = Customer()
            val escrow =
                body(
                    seller.post(
                        "/v1/offers/claim",
                        mapOf("inviteCode" to body(created)["inviteCode"].asString(), "destination" to "telebirr:${seller.phone}"),
                    ),
                )
            assertEquals("SELLER", escrow["role"].asString())
            assertEquals("505000", escrow["deposit"]["minor"].asString(), "the buyer pays the fee on top")
            assertEquals("500000", escrow["sellerReceives"]["minor"].asString())
        }

        @Test
        fun `mutations need an idempotency key, and a retry replays the first answer`() {
            val seller = Customer()
            val missing = seller.post("/v1/offers", mapOf("role" to "SELLER"), key = null)
            assertEquals(400, missing.statusCode())
            assertEquals("idempotency-key-missing", problem(missing))
            val buyer = Customer()
            val id = awaitingDeposit(seller, buyer)
            val key = UUID.randomUUID().toString()
            val first = buyer.post("/v1/escrows/$id/cancel", key = key)
            val retry = buyer.post("/v1/escrows/$id/cancel", key = key)
            assertEquals(200, first.statusCode())
            assertEquals(first.body(), retry.body())
            assertEquals("true", retry.headers().firstValue("Idempotent-Replayed").orElse(null))
        }

        @Test
        fun `either party can dispute a funded escrow`() {
            val seller = Customer()
            val buyer = Customer()
            val id = awaitingDeposit(seller, buyer)
            escrows.confirmDeposit(UUID.fromString(id), "telebirr:coreapi", "IN-$id", Money.parse("5000.00"), "system:deposit-claims")
            assertEquals(400, buyer.post("/v1/escrows/$id/disputes", mapOf<String, String>()).statusCode())
            val disputed = buyer.post("/v1/escrows/$id/disputes", mapOf("reason" to "The phone does not turn on."))
            assertEquals("DISPUTED", body(disputed)["state"].asString())
            assertEquals(emptyList(), actions(body(seller.get("/v1/escrows/$id"))))
        }

        @Test
        fun `the database keeps offer terms fixed and a claim final`() {
            val seller = Customer()
            val buyer = Customer()
            val offerId = UUID.fromString(body(offer(seller))["offer"]["id"].asString())
            assertFails { jdbc.sql("UPDATE escrow_offers SET amount = 1 WHERE id = :id").param("id", offerId).update() }
            assertFails { jdbc.sql("DELETE FROM escrow_offers WHERE id = :id").param("id", offerId).update() }
            val id = awaitingDeposit(seller, buyer)
            val claimed =
                jdbc
                    .sql(
                        "SELECT id FROM escrow_offers WHERE escrow_id = :e",
                    ).param("e", UUID.fromString(id))
                    .query(UUID::class.java)
                    .single()
            assertNotNull(claimed)
            assertFails {
                jdbc
                    .sql(
                        "UPDATE escrow_offers SET claimed_by = :b WHERE id = :id",
                    ).param("b", "user:${UUID.randomUUID()}")
                    .param("id", claimed)
                    .update()
            }
        }
    }

/** Per-user and per-address limits on core-api (roadmap 4.3). */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "audit.anchors.enabled=false",
        "ledger.snapshots.enabled=false",
        "escrow.timers.enabled=false",
        "payments.inbox.enabled=false",
        "payments.payouts.enabled=false",
        "payments.resolver.enabled=false",
        "api.rate-limits.per-user-per-minute=3",
        "api.rate-limits.per-address-per-minute=6",
    ],
)
@Import(TestcontainersConfiguration::class, TestTokens.Configuration::class)
class CoreApiRateLimitTest
    @Autowired
    constructor(
        @Value("\${local.server.port}") private val port: Int,
    ) {
        private val http = HttpClient.newHttpClient()

        private fun me(token: String) =
            http.send(
                HttpRequest.newBuilder(URI("http://localhost:$port/v1/me")).header("Authorization", "Bearer $token").build(),
                HttpResponse.BodyHandlers.ofString(),
            )

        @Test
        @Tag("security")
        fun `one account, then one address, is cut off with a problem and Retry-After`() {
            val busy = TestTokens.customer()
            repeat(3) { assertEquals(200, me(busy).statusCode()) }
            val limited = me(busy)
            assertEquals(429, limited.statusCode())
            assertEquals("60", limited.headers().firstValue("Retry-After").orElse(null))
            assertTrue(limited.body().contains("urn:escrow:problem:rate-limited"))

            // Other accounts from the same address get the address's remaining allowance, then nothing.
            assertEquals(200, me(TestTokens.customer()).statusCode())
            assertEquals(200, me(TestTokens.customer()).statusCode())
            assertEquals(429, me(TestTokens.customer()).statusCode())
            assertEquals(429, me("not-even-a-token").statusCode(), "the address limit applies before any token is checked")
        }
    }
