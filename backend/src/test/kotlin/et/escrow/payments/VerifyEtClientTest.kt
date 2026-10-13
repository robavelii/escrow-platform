package et.escrow.payments

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.equalToJson
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.github.tomakehurst.wiremock.core.WireMockConfiguration.options
import com.github.tomakehurst.wiremock.stubbing.Scenario
import et.escrow.ops.SystemFlags
import et.escrow.shared.Ids
import et.escrow.shared.Money
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.slf4j.LoggerFactory
import org.springframework.boot.convert.ApplicationConversionService
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import java.time.Duration
import java.time.Instant
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Contract tests against WireMock stubs of the documented Verify.ET responses. All data is synthetic. */
class VerifyEtClientTest {
    private val server = WireMockServer(options().dynamicPort())
    private val apiKey = "VERIFY_BANK_ET_test_secret_0000"
    private val logs = ListAppender<ILoggingEvent>()
    private val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger

    private fun client(
        perSecond: Int = 100,
        readTimeout: Duration = Duration.ofSeconds(2),
    ) = VerifyEtClient(
        "http://localhost:${server.port()}",
        apiKey,
        Duration.ofSeconds(8),
        Duration.ofSeconds(1),
        readTimeout,
        VerifyEtClient.breaker("test-${Ids.newId()}"),
        VerifyEtClient.limiter(perSecond, "test-${Ids.newId()}"),
    )

    private val request = VerificationRequest(Ids.newId(), "telebirr", "DET1AB2C3D")

    private fun receipt(
        amount: String = "5000.37",
        reference: String = "DET1AB2C3D",
        currency: String = "ETB",
    ) = """
        {"bank":"telebirr","status":"success","verified":true,"amount":$amount,"currency":"$currency",
         "senderName":"Test Buyer","receiverName":"Test Escrow Wallet","receiverAccount":"2519****0000",
         "referenceNumber":"$reference","timestamp":"2026-10-13T09:15:30.000Z",
         "confirmationHistory":{"scope":"account","isFirstConfirmation":true,"confirmedBefore":false,"confirmationCount":1},
         "settlementAccountMatch":{"matched":true,"matchType":"exact","ambiguous":false}}
        """.trimIndent()

    private fun completed(receipt: String = receipt()) =
        """
        {"success":true,"message":"ok","data":[$receipt],"requestId":"req-1",
         "verification":{"requestId":"req-1","processingStatus":"completed","status":"success","verified":true},
         "links":{"statusUrl":"/api/verify/req-1"}}
        """.trimIndent()

    private fun stubVerify(
        status: Int,
        body: String = "{}",
        headers: Map<String, String> = emptyMap(),
    ) {
        val response = aResponse().withStatus(status).withHeader("Content-Type", "application/json").withBody(body)
        headers.forEach { (k, v) -> response.withHeader(k, v) }
        server.stubFor(post(urlPathEqualTo("/api/verify")).willReturn(response))
    }

    @BeforeEach
    fun start() {
        server.start()
        logs.start()
        root.addAppender(logs)
    }

    @AfterEach
    fun stop() {
        root.detachAppender(logs)
        server.stop()
        assertTrue(logs.list.none { apiKey in it.formattedMessage }, "the API key never reaches a log line")
    }

    @Test
    fun `a verified receipt becomes evidence with the exact amount`() {
        stubVerify(200, completed())
        val outcome = assertIs<VerificationOutcome.Verified>(client().verify(request))
        val evidence = outcome.evidence
        assertEquals(Money.parse("5000.37"), evidence.amount)
        assertEquals("2519****0000", evidence.receiverAccount)
        assertEquals("Test Escrow Wallet", evidence.receiverName)
        assertEquals("Test Buyer", evidence.senderName)
        assertEquals(Instant.parse("2026-10-13T09:15:30Z"), evidence.transactionTime)
        assertEquals(true, evidence.firstConfirmation)
        assertEquals(SettlementMatch(matched = true, ambiguous = false), evidence.settlementMatch)
        assertContains(evidence.rawRedacted, "DET1AB2C3D")

        server.verify(
            postRequestedFor(urlPathEqualTo("/api/verify"))
                .withQueryParam("waitMs", equalTo("8000"))
                .withHeader("x-api-key", equalTo(apiKey))
                .withHeader("Idempotency-Key", equalTo(request.claimId.toString()))
                .withRequestBody(equalToJson("""{"bank":"telebirr","transactionNumber":"DET1AB2C3D"}""")),
        )
    }

    @Test
    fun `amounts are converted to centimes exactly and never rounded`() {
        for ((json, expected) in listOf("5000" to "5000.00", "4950.1" to "4950.10", "0.07" to "0.07", "5000.370" to "5000.37")) {
            server.resetAll()
            stubVerify(200, completed(receipt(amount = json)))
            assertEquals(Money.parse(expected), assertIs<VerificationOutcome.Verified>(client().verify(request)).evidence.amount, json)
        }
        for (bad in listOf("5000.375", "-5", "0", "\"lots\"", "null")) {
            server.resetAll()
            stubVerify(200, completed(receipt(amount = bad)))
            val outcome = assertIs<VerificationOutcome.Unavailable>(client().verify(request), bad)
            assertEquals(Severity.CRITICAL, outcome.severity)
        }
    }

    @Test
    fun `a reference that cannot be verified is reported as such`() {
        stubVerify(
            200,
            """{"success":true,"data":[{"verified":false,"status":"not_found"}],"verification":{"processingStatus":"completed","status":"not_found","verified":false}}""",
        )
        assertEquals(VerificationOutcome.NotVerified("not_found"), client().verify(request))
    }

    @Test
    fun `a receipt for another reference or currency is not accepted as evidence`() {
        stubVerify(200, completed(receipt(reference = "DET9ZZ9ZZ9")))
        assertIs<VerificationOutcome.NotVerified>(client().verify(request))
        server.resetAll()
        stubVerify(200, completed(receipt(currency = "USD")))
        assertIs<VerificationOutcome.NotVerified>(client().verify(request))
    }

    @Test
    fun `a queued verification is polled until completed`() {
        stubVerify(
            202,
            """{"success":true,"data":[],"requestId":"req-9","verification":{"requestId":"req-9","processingStatus":"queued","status":"pending","verified":false},"links":{"statusUrl":"/api/verify/req-9","pollAfterMs":1500}}""",
        )
        val client = client()
        assertEquals(VerificationOutcome.Queued("req-9", Duration.ofMillis(1500)), client.verify(request))

        server.stubFor(
            get(urlPathEqualTo("/api/verify/req-9"))
                .inScenario("poll")
                .whenScenarioStateIs(Scenario.STARTED)
                .willReturn(
                    aResponse()
                        .withStatus(
                            200,
                        ).withBody("""{"data":{"requestId":"req-9","processingStatus":"running","status":"pending","verified":false}}"""),
                ).willSetStateTo("done"),
        )
        server.stubFor(
            get(urlPathEqualTo("/api/verify/req-9"))
                .inScenario("poll")
                .whenScenarioStateIs("done")
                .willReturn(
                    aResponse()
                        .withStatus(
                            200,
                        ).withBody(
                            """{"data":${receipt().replace(
                                "\"status\":\"success\"",
                                "\"processingStatus\":\"completed\",\"status\":\"success\"",
                            )}}""",
                        ),
                ),
        )
        assertEquals(VerificationOutcome.Queued("req-9", null), client.status(request, "req-9"))
        val done = assertIs<VerificationOutcome.Verified>(client.status(request, "req-9"))
        assertEquals(Money.parse("5000.37"), done.evidence.amount)
        server.verify(2, getRequestedFor(urlPathEqualTo("/api/verify/req-9")).withHeader("x-api-key", equalTo(apiKey)))
    }

    @Test
    fun `a completed status without the receipt fetches it with the same idempotency key`() {
        server.stubFor(
            get(urlPathEqualTo("/api/verify/req-7"))
                .willReturn(
                    aResponse()
                        .withStatus(
                            200,
                        ).withBody("""{"data":{"requestId":"req-7","processingStatus":"completed","status":"success","verified":true}}"""),
                ),
        )
        stubVerify(200, completed())
        assertIs<VerificationOutcome.Verified>(client().status(request, "req-7"))
        server.verify(1, postRequestedFor(urlPathEqualTo("/api/verify")).withHeader("Idempotency-Key", equalTo(request.claimId.toString())))

        server.stubFor(
            get(urlPathEqualTo("/api/verify/req-8"))
                .willReturn(
                    aResponse()
                        .withStatus(
                            200,
                        ).withBody(
                            """{"data":{"requestId":"req-8","processingStatus":"completed","status":"not_found","verified":false}}""",
                        ),
                ),
        )
        assertEquals(VerificationOutcome.NotVerified("not_found"), client().status(request, "req-8"))
    }

    @Test
    fun `every documented error maps to a delay, never to a verification`() {
        val expected =
            mapOf(
                402 to Severity.OPS_ALERT,
                429 to Severity.TRANSIENT,
                503 to Severity.TRANSIENT,
                500 to Severity.TRANSIENT,
                401 to Severity.CRITICAL,
                403 to Severity.CRITICAL,
                409 to Severity.CRITICAL,
                422 to Severity.CRITICAL,
                418 to Severity.CRITICAL,
            )
        for ((status, severity) in expected) {
            server.resetAll()
            stubVerify(status, completed(), mapOf("Retry-After" to "7"))
            val outcome = assertIs<VerificationOutcome.Unavailable>(client().verify(request), "status $status")
            assertEquals(severity, outcome.severity, "status $status")
            if (status == 429 || status == 503) assertEquals(Duration.ofSeconds(7), outcome.retryAfter)
        }
    }

    @Test
    fun `no status or body other than a well-formed 200 or 202 ever verifies`() {
        val bodies =
            listOf(completed(), "not json", "[1,2]", "", """{"verification":{"verified":true}}""", """{"data":[{"verified":true}]}""")
        for (status in listOf(200, 201, 204, 301, 400, 404, 409, 500, 502, 504)) {
            for (body in bodies) {
                if (status == 200 && body == completed()) continue
                server.resetAll()
                stubVerify(status, body)
                val outcome = client().verify(request)
                assertFalse(outcome is VerificationOutcome.Verified, "status $status, body $body")
            }
        }
    }

    @Test
    fun `a timeout is transient and says nothing about the transfer`() {
        server.stubFor(
            post(urlPathEqualTo("/api/verify")).willReturn(aResponse().withStatus(200).withBody(completed()).withFixedDelay(1500)),
        )
        val outcome = assertIs<VerificationOutcome.Unavailable>(client(readTimeout = Duration.ofMillis(300)).verify(request))
        assertEquals(Severity.TRANSIENT, outcome.severity)
        assertNull(outcome.requestId)
    }

    @Test
    fun `repeated server errors open the circuit and stop calling Verify ET`() {
        stubVerify(503)
        val client = client()
        repeat(10) { client.verify(request) }
        val calls = server.allServeEvents.size
        val outcome = assertIs<VerificationOutcome.Unavailable>(client.verify(request))
        assertContains(outcome.reason, "circuit is open")
        assertEquals(calls, server.allServeEvents.size, "no request while the circuit is open")
    }

    @Test
    fun `the rate limiter refuses calls beyond the configured rate`() {
        stubVerify(200, completed())
        val client = client(perSecond = 1)
        assertIs<VerificationOutcome.Verified>(client.verify(request))
        val refused = assertIs<VerificationOutcome.Unavailable>(client.verify(request))
        assertEquals(Severity.TRANSIENT, refused.severity)
        assertEquals(1, server.allServeEvents.size)
    }

    @Test
    fun `the kill switch stops every call, and other providers are refused`() {
        stubVerify(200, completed())
        val off = VerifyEtVerifier(client()) { false }
        assertEquals(Severity.TRANSIENT, assertIs<VerificationOutcome.Unavailable>(off.verify(request)).severity)
        assertIs<VerificationOutcome.Unavailable>(off.poll(request, "req-1"))
        assertEquals(0, server.allServeEvents.size, "nothing is sent while switched off")

        val on = VerifyEtVerifier(client()) { true }
        assertIs<VerificationOutcome.Verified>(on.verify(request))
        val cbe = request.copy(provider = "cbe")
        assertEquals(Severity.CRITICAL, assertIs<VerificationOutcome.Unavailable>(on.verify(cbe)).severity)
    }

    @Test
    fun `the API key appears in no outcome or description`() {
        stubVerify(401, """{"error":{"code":"INVALID_KEY","message":"key $apiKey is invalid"}}""")
        val client = client()
        val outcome = client.verify(request)
        assertFalse(apiKey in outcome.toString())
        assertFalse(apiKey in client.toString())
    }

    @Test
    fun `the verifier exists only when an API key is configured`() {
        val runner =
            ApplicationContextRunner()
                .withInitializer { it.beanFactory.conversionService = ApplicationConversionService.getSharedInstance() }
                .withUserConfiguration(VerifyEtConfiguration::class.java)
                .withBean(SystemFlags::class.java, { Mockito.mock(SystemFlags::class.java) })
        runner.run { assertFalse(it.containsBean("verifyEtVerifier")) }
        runner.withPropertyValues("VERIFY_ET_API_KEY=$apiKey").run { assertTrue(it.containsBean("verifyEtVerifier")) }
    }
}
