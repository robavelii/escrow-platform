package et.escrow.api

import et.escrow.TestcontainersConfiguration
import et.escrow.escrow.EscrowService
import et.escrow.escrow.FeePayer
import et.escrow.escrow.NewAgreement
import et.escrow.escrow.Party
import et.escrow.identity.TestTokens
import et.escrow.ops.AlertSeverity
import et.escrow.ops.Alerts
import et.escrow.ops.SystemFlag
import et.escrow.ops.SystemFlags
import et.escrow.shared.Money
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val ACCESS = "valid-access-assertion"

/** admin-api v1, part 1 (roadmap 4.4): Cloudflare Access in front, then the console's reads, approvals and kill switch. */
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
        "recon.enabled=false",
        "api.rate-limits.per-user-per-minute=10000",
        "api.rate-limits.per-address-per-minute=10000",
    ],
)
@Import(TestcontainersConfiguration::class, TestTokens.Configuration::class, AdminApiTest.Access::class)
class AdminApiTest
    @Autowired
    constructor(
        @Value("\${local.server.port}") private val port: Int,
        private val escrows: EscrowService,
        private val flags: SystemFlags,
        private val alerts: Alerts,
    ) {
        private val http = HttpClient.newHttpClient()
        private val json = JsonMapper()
        private val maker = TestTokens.operator()
        private val checker = TestTokens.operator()

        /** Cloudflare Access, as the tests see it: one assertion is valid. */
        @TestConfiguration(proxyBeanMethods = false)
        class Access {
            @Bean
            @Primary
            fun testAccessAssertions() = AccessAssertions { it == ACCESS }
        }

        private fun send(
            method: String,
            path: String,
            token: String? = maker,
            body: Any? = null,
            access: String? = ACCESS,
            key: String? = if (method == "POST") UUID.randomUUID().toString() else null,
        ): HttpResponse<String> {
            val request = HttpRequest.newBuilder(URI("http://localhost:$port$path")).header("Content-Type", "application/json")
            token?.let { request.header("Authorization", "Bearer $it") }
            access?.let { request.header(CloudflareAccessFilter.HEADER, it) }
            key?.let { request.header("Idempotency-Key", it) }
            val publisher =
                body?.let { HttpRequest.BodyPublishers.ofString(json.writeValueAsString(it)) } ?: HttpRequest.BodyPublishers.noBody()
            return http.send(request.method(method, publisher).build(), HttpResponse.BodyHandlers.ofString())
        }

        private fun get(
            path: String,
            token: String? = maker,
        ) = send("GET", path, token)

        private fun post(
            path: String,
            body: Any? = null,
            token: String? = maker,
        ) = send("POST", path, token, body)

        private fun body(response: HttpResponse<String>): JsonNode = json.readTree(response.body())

        private fun problem(response: HttpResponse<String>) = body(response)["type"].asString().removePrefix("urn:escrow:problem:")

        private fun flag(
            controls: JsonNode,
            key: String,
        ) = controls["flags"].first { it["key"].asString() == key }["enabled"].asBoolean()

        @Test
        fun `operator routes need a valid Cloudflare Access assertion before anything else`() {
            val missing = send("GET", "/admin/v1/me", access = null)
            assertEquals(403, missing.statusCode())
            assertEquals("access-required", problem(missing))
            assertEquals("access-required", problem(send("GET", "/admin/v1/me", access = "forged")))
            assertEquals("access-required", problem(send("GET", "/admin/v1/me", token = null, access = null)), "checked before the token")
            assertEquals(200, get("/admin/v1/me").statusCode())
            assertEquals(401, get("/admin/v1/me", token = null).statusCode())

            // Customer routes do not go through Access.
            assertEquals(200, send("GET", "/v1/me", TestTokens.customer(), access = null).statusCode())
        }

        @Test
        fun `the console learns who is signed in`() {
            val me = body(get("/admin/v1/me", TestTokens.operator(username = "robel-test")))
            assertEquals("robel-test", me["username"].asString())
            assertEquals(true, me["mfa"].asBoolean())
        }

        @Test
        fun `the overview says what waits for whom, and approvals name their requester`() {
            val named = TestTokens.operator(username = "checker-${UUID.randomUUID().toString().take(6)}")
            val before = body(get("/admin/v1/overview"))
            assertTrue(before["dailyPayoutLimit"]["minor"].asString().toLong() > 0)
            assertTrue(before["queues"]["depositReview"].asInt() >= 0)
            val mine = body(get("/admin/v1/overview", named))["approvalsWaitingForYou"].asInt()

            val requested =
                body(
                    post(
                        "/admin/v1/approvals",
                        mapOf(
                            "action" to "SET_FLAG",
                            "payload" to mapOf("key" to "verify_et_enabled", "enabled" to true),
                            "reason" to "overview",
                        ),
                        token = named,
                    ),
                )
            val username = body(get("/admin/v1/me", named))["username"].asString()
            assertEquals(username, requested["requestedByName"].asString())
            assertEquals(before["approvalsWaitingForYou"].asInt() + 1, body(get("/admin/v1/overview"))["approvalsWaitingForYou"].asInt())
            assertEquals(mine, body(get("/admin/v1/overview", named))["approvalsWaitingForYou"].asInt(), "not their own request")
            val listed = body(get("/admin/v1/approvals"))["items"].first { it["id"].asString() == requested["id"].asString() }
            assertEquals(username, listed["requestedByName"].asString())
            post("/admin/v1/approvals/${requested["id"].asString()}/cancel", token = named)
        }

        @Test
        fun `the kill switch is one operator, lifting it is two`() {
            val paused = post("/admin/v1/controls/flags/payouts_paused/make-safe", mapOf("reason" to "wallet does not reconcile"))
            assertEquals(200, paused.statusCode(), paused.body())
            assertTrue(flag(body(paused), "payouts_paused"))
            assertEquals(404, post("/admin/v1/controls/flags/no_such_flag/make-safe", mapOf("reason" to "x")).statusCode())

            val requested =
                post(
                    "/admin/v1/approvals",
                    mapOf(
                        "action" to "SET_FLAG",
                        "payload" to mapOf("key" to "payouts_paused", "enabled" to false),
                        "reason" to "reconciled",
                    ),
                )
            assertEquals(201, requested.statusCode(), requested.body())
            val id = body(requested)["id"].asString()
            assertEquals("PENDING", body(requested)["status"].asString())
            assertTrue(body(get("/admin/v1/approvals"))["items"].any { it["id"].asString() == id })

            val selfApproved = post("/admin/v1/approvals/$id/approve")
            assertEquals(409, selfApproved.statusCode(), "the maker cannot be the checker")
            assertTrue(flag(body(get("/admin/v1/controls")), "payouts_paused"))

            val approved = post("/admin/v1/approvals/$id/approve", mapOf("note" to "checked the wallet"), token = checker)
            assertEquals(200, approved.statusCode(), approved.body())
            assertEquals("APPROVED", body(approved)["status"].asString())
            assertEquals(false, flag(body(get("/admin/v1/controls")), "payouts_paused"))
            assertEquals(409, post("/admin/v1/approvals/$id/reject", mapOf("note" to "too late"), token = checker).statusCode())

            val trail = body(get("/admin/v1/audit?entityType=system_flag&entityId=payouts_paused"))["items"]
            assertTrue(trail.size() >= 2, trail.toString())
        }

        @Test
        fun `approvals are checked when requested, and rejected or cancelled with a reason`() {
            val safeMove =
                post(
                    "/admin/v1/approvals",
                    mapOf("action" to "SET_FLAG", "payload" to mapOf("key" to "payouts_paused", "enabled" to true), "reason" to "pause"),
                )
            assertEquals(422, safeMove.statusCode())
            assertEquals("invalid-approval", problem(safeMove))
            val unknown =
                post(
                    "/admin/v1/approvals",
                    mapOf(
                        "action" to "DELETE_EVERYTHING",
                        "payload" to emptyMap<String, Any>(),
                        "reason" to "x",
                    ),
                )
            assertEquals(422, unknown.statusCode())

            fun request() =
                body(
                    post(
                        "/admin/v1/approvals",
                        mapOf(
                            "action" to "SET_FLAG",
                            "payload" to mapOf("key" to "verify_et_enabled", "enabled" to true),
                            "reason" to "on",
                        ),
                    ),
                )["id"].asString()

            val rejected = request()
            assertEquals(400, post("/admin/v1/approvals/$rejected/reject", mapOf("note" to " "), token = checker).statusCode())
            val decided = post("/admin/v1/approvals/$rejected/reject", mapOf("note" to "not yet"), token = checker)
            assertEquals("REJECTED", body(decided)["status"].asString(), decided.body())

            val cancelled = request()
            assertEquals("CANCELLED", body(post("/admin/v1/approvals/$cancelled/cancel"))["status"].asString())
            assertEquals(404, post("/admin/v1/approvals/${UUID.randomUUID()}/approve", token = checker).statusCode())
        }

        @Test
        fun `admin writes need an idempotency key`() {
            val before = flags.isOn(SystemFlag.VERIFY_ET_ENABLED)
            val response =
                send("POST", "/admin/v1/controls/flags/verify_et_enabled/make-safe", body = mapOf("reason" to "x"), key = null)
            assertEquals(400, response.statusCode(), response.body())
            assertEquals(before, flags.isOn(SystemFlag.VERIFY_ET_ENABLED))
        }

        @Test
        fun `alerts are listed and acknowledged with a note`() {
            val raised =
                alerts.raise(
                    "TEST_ALERT",
                    UUID.randomUUID().toString(),
                    AlertSeverity.CRITICAL,
                    "something broke",
                    actor = "system:test",
                )
            val listed = body(get("/admin/v1/alerts"))["items"]
            assertTrue(listed.any { it["id"].asString() == raised.id.toString() })
            assertEquals(400, post("/admin/v1/alerts/${raised.id}/acknowledge", mapOf("note" to "")).statusCode())
            val acknowledged = post("/admin/v1/alerts/${raised.id}/acknowledge", mapOf("note" to "looked into it"))
            assertEquals(200, acknowledged.statusCode(), acknowledged.body())
            assertNotNull(body(acknowledged)["acknowledgedAt"])
            assertEquals(409, post("/admin/v1/alerts/${raised.id}/acknowledge", mapOf("note" to "again")).statusCode())
            assertEquals(404, post("/admin/v1/alerts/${UUID.randomUUID()}/acknowledge", mapOf("note" to "x")).statusCode())
        }

        @Test
        fun `an escrow reads in full, with a balanced ledger`() {
            val escrow =
                escrows.create(
                    NewAgreement(
                        buyerId = "user:${UUID.randomUUID()}",
                        sellerId = "user:${UUID.randomUUID()}",
                        amount = Money.parse("5000.00"),
                        feeBasisPoints = 100,
                        feePayer = FeePayer.SELLER,
                        description = "Admin API test",
                        deliveryDeadline = Instant.now().plus(3, ChronoUnit.DAYS),
                        inspectionHours = 48,
                        termsVersion = "test",
                        payoutDestination = "telebirr:0911111111",
                        refundDestination = "telebirr:0922222222",
                    ),
                    "system:test",
                )
            escrows.accept(escrow.id, Party.BUYER, escrow.buyerId)
            escrows.accept(escrow.id, Party.SELLER, escrow.sellerId)
            val reference =
                "DA" +
                    UUID
                        .randomUUID()
                        .toString()
                        .filter(Char::isLetterOrDigit)
                        .uppercase()
                        .take(8)
            escrows.confirmDeposit(escrow.id, "telebirr:admin", reference, Money.parse("5000.00"), "system:test")

            val detail = get("/admin/v1/escrows/${escrow.id}")
            assertEquals(200, detail.statusCode(), detail.body())
            assertEquals("500000", body(detail)["summary"]["deposit"]["minor"].asString())
            assertEquals("telebirr:0911111111", body(detail)["payoutDestination"].asString())
            assertEquals("system", body(detail)["history"].first()["actorName"].asString(), "the creator here is system:test")
            assertTrue(body(detail)["history"].size() >= 3)

            val ledger = body(get("/admin/v1/escrows/${escrow.id}/ledger"))["items"]
            assertTrue(ledger.size() >= 2)
            val totals =
                ledger
                    .groupBy(
                        { it["side"].asString() },
                        { it["amount"]["minor"].asString().toLong() },
                    ).mapValues { it.value.sum() }
            assertEquals(totals["DEBIT"], totals["CREDIT"], "every transaction balances")

            assertEquals(404, get("/admin/v1/escrows/${UUID.randomUUID()}").statusCode())
            assertEquals(403, get("/admin/v1/escrows/${escrow.id}", TestTokens.customer()).statusCode())
        }

        @Test
        fun `escrows are found by reference, id, Telebirr number or description`() {
            val number = "09" + (10_000_000..99_999_999).random()
            val word = "Searchable" + UUID.randomUUID().toString().take(8)
            val escrow =
                escrows.create(
                    NewAgreement(
                        buyerId = "user:${UUID.randomUUID()}",
                        sellerId = "user:${UUID.randomUUID()}",
                        amount = Money.parse("50.00"),
                        feeBasisPoints = 100,
                        feePayer = FeePayer.SELLER,
                        description = "$word lamp",
                        deliveryDeadline = Instant.now().plus(3, ChronoUnit.DAYS),
                        inspectionHours = 48,
                        termsVersion = "test",
                        payoutDestination = "telebirr:$number",
                        refundDestination = null,
                    ),
                    "system:test",
                )

            fun found(query: String): List<String> =
                (body(get("/admin/v1/escrows?q=" + URLEncoder.encode(query, Charsets.UTF_8)))["items"] as Iterable<JsonNode>)
                    .map { it["escrowId"].asString() }

            val typed =
                escrow.reference
                    .lowercase()
                    .replace("-", "")
                    .removePrefix("esc")
            assertEquals(listOf(escrow.id.toString()), found(typed), "a reference typed any way")
            assertEquals(listOf(escrow.id.toString()), found(escrow.id.toString()))
            assertEquals(listOf(escrow.id.toString()), found("+251 " + number.drop(1)), "a number in its international form")
            assertEquals(listOf(escrow.id.toString()), found(word.lowercase()))
            assertEquals(emptyList<String>(), found("100%_"), "wildcards are literal")

            val summary = body(get("/admin/v1/escrows?q=${escrow.reference}&state=DRAFT"))["items"].single()
            assertEquals(escrow.reference, summary["reference"].asString())
            assertEquals("telebirr:$number", summary["payoutDestination"].asString())
            assertTrue(body(get("/admin/v1/escrows?q=${escrow.reference}&state=FUNDED&state=DISPUTED"))["items"].isEmpty)
            assertEquals(escrow.reference, body(get("/admin/v1/escrows/${escrow.id}"))["summary"]["reference"].asString())

            val unknown = get("/admin/v1/escrows?state=SOLD")
            assertEquals(400, unknown.statusCode())
            assertEquals(403, get("/admin/v1/escrows", TestTokens.customer()).statusCode())
        }

        @Test
        fun `queues and devices list`() {
            for (path in listOf("payouts-unknown", "deposit-review", "disputes", "unallocated-receipts")) {
                val response = get("/admin/v1/queues/$path")
                assertEquals(200, response.statusCode(), "$path: ${response.body()}")
                assertTrue(body(response)["items"].isArray)
            }
            val devices = get("/admin/v1/devices")
            assertEquals(200, devices.statusCode(), devices.body())
            assertTrue(body(devices)["items"].isArray)
        }
    }

/** One jar, two deployables: the customer deployable serves no operator routes. */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "app.roles=api",
        "admin.cloudflare-access.required=false",
        "audit.anchors.enabled=false",
        "ledger.snapshots.enabled=false",
        "escrow.timers.enabled=false",
        "payments.inbox.enabled=false",
        "payments.payouts.enabled=false",
        "payments.resolver.enabled=false",
        "payments.deposit-claims.enabled=false",
        "payments.device-deposits.enabled=false",
        "payments.payout-verification.enabled=false",
        "recon.enabled=false",
    ],
)
@Import(TestcontainersConfiguration::class, TestTokens.Configuration::class)
class DeployableRolesTest
    @Autowired
    constructor(
        @Value("\${local.server.port}") private val port: Int,
    ) {
        private val http = HttpClient.newHttpClient()

        private fun get(
            path: String,
            token: String,
        ) = http.send(
            HttpRequest
                .newBuilder(URI("http://localhost:$port$path"))
                .header("Authorization", "Bearer $token")
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )

        @Test
        fun `the api deployable serves core-api only`() {
            assertEquals(404, get("/admin/v1/me", TestTokens.operator()).statusCode())
            assertEquals(200, get("/v1/me", TestTokens.customer()).statusCode())
        }
    }
