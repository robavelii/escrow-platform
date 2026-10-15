package et.escrow.api

import et.escrow.TestcontainersConfiguration
import et.escrow.escrow.EscrowException
import et.escrow.escrow.EscrowService
import et.escrow.escrow.FeePayer
import et.escrow.escrow.NewAgreement
import et.escrow.identity.TestTokens
import et.escrow.shared.Ids
import et.escrow.shared.Money
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.sql.Timestamp
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "audit.anchors.enabled=false",
        "ledger.snapshots.enabled=false",
        "escrow.timers.enabled=false",
        "payments.inbox.enabled=false",
        "payments.payouts.enabled=false",
        "payments.resolver.enabled=false",
        "api.idempotency.cleanup.enabled=false",
    ],
)
@Import(TestcontainersConfiguration::class, TestTokens.Configuration::class, IdempotencyFilterTest.TestEndpoints::class)
class IdempotencyFilterTest
    @Autowired
    constructor(
        @Value("\${local.server.port}") private val port: Int,
        private val jdbc: JdbcClient,
        private val tx: TransactionTemplate,
    ) {
        /** Mutating endpoints with real effects (escrows in the database), so tests can count what actually happened. */
        @RestController
        @RequestMapping("/v1/test/escrows")
        class TestEndpoints(
            private val escrows: EscrowService,
        ) {
            data class Create(
                val tag: String,
                val amount: String,
                val failAfterCreate: Boolean = false,
            )

            @PostMapping
            fun create(
                @RequestBody request: Create,
            ): ResponseEntity<Map<String, String>> {
                val escrow =
                    escrows.create(
                        NewAgreement(
                            buyerId = "user:buyer-${request.tag}",
                            sellerId = "user:seller-${request.tag}",
                            amount = Money.parse(request.amount),
                            feeBasisPoints = 100,
                            feePayer = FeePayer.SELLER,
                            description = "idempotency ${request.tag}",
                            deliveryDeadline = Instant.now().plus(3, ChronoUnit.DAYS),
                            inspectionHours = 48,
                            termsVersion = "2026-10-v1",
                            payoutDestination = "telebirr:0911000000",
                        ),
                        "user:buyer-${request.tag}",
                    )
                check(!request.failAfterCreate) { "failed after the escrow was created" }
                return ResponseEntity.status(201).body(mapOf("id" to escrow.id.toString()))
            }

            @PostMapping("/{id}/cancel")
            fun cancel(
                @PathVariable id: UUID,
            ) = mapOf("state" to escrows.cancel(id, "user:test").state.name)

            @GetMapping("/{id}")
            fun get(
                @PathVariable id: UUID,
            ) = mapOf("state" to escrows.find(id).state.name)

            @ExceptionHandler(EscrowException::class)
            fun conflict(e: EscrowException) = ResponseEntity.status(409).body(mapOf("error" to e.message))
        }

        private val http = HttpClient.newHttpClient()
        private val tag = Ids.newId().toString().takeLast(12)
        private val caller = TestTokens.customer()

        private fun post(
            path: String,
            body: String = "",
            key: String? = null,
            token: String = caller,
        ): HttpResponse<String> {
            val request =
                HttpRequest
                    .newBuilder(URI("http://localhost:$port$path"))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer $token")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
            key?.let { request.header(IdempotencyFilter.HEADER, it) }
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
        }

        private fun create(
            key: String?,
            tag: String = this.tag,
            amount: String = "5000.00",
            failAfterCreate: Boolean = false,
        ) = post("/v1/test/escrows", """{"tag":"$tag","amount":"$amount","failAfterCreate":$failAfterCreate}""", key)

        private fun escrowsCreated(tag: String = this.tag) =
            jdbc
                .sql("SELECT count(*) FROM agreements WHERE description = :d")
                .param("d", "idempotency $tag")
                .query(Long::class.java)
                .single()

        private fun stored(key: String) =
            jdbc
                .sql("SELECT count(*) FROM api_idempotency_keys WHERE idempotency_key = :key")
                .param("key", key)
                .query(Long::class.java)
                .single()

        private fun key() = "key-${Ids.newId()}"

        private fun idOf(response: HttpResponse<String>) =
            UUID.fromString(Regex("\"id\":\"([^\"]+)\"").find(response.body())!!.groupValues[1])

        @Test
        fun `a mutating request without a key is refused with a problem response and has no effect`() {
            val response = create(key = null)
            assertEquals(400, response.statusCode())
            assertEquals("application/problem+json", response.headers().firstValue("Content-Type").get())
            assertContains(response.body(), "urn:escrow:problem:idempotency-key-missing")
            assertEquals(0, escrowsCreated())
        }

        @Test
        fun `malformed keys are refused`() {
            for (bad in listOf("has space", "x".repeat(256))) {
                val response = create(key = bad)
                assertEquals(400, response.statusCode(), bad)
                assertContains(response.body(), "idempotency-key-invalid")
            }
            assertEquals(0, escrowsCreated())
        }

        @Test
        fun `a retried request replays the original response and runs once`() {
            val key = key()
            val first = create(key)
            assertEquals(201, first.statusCode())
            assertTrue(first.headers().firstValue(IdempotencyFilter.REPLAYED).isEmpty)

            val retry = create(key)
            assertEquals(201, retry.statusCode())
            assertEquals(first.body(), retry.body())
            assertEquals("true", retry.headers().firstValue(IdempotencyFilter.REPLAYED).get())
            assertEquals(1, escrowsCreated())
        }

        @Test
        fun `a key reused for a different request is rejected`() {
            val key = key()
            assertEquals(201, create(key).statusCode())
            val differentBody = create(key, amount = "6000.00")
            assertEquals(422, differentBody.statusCode())
            assertContains(differentBody.body(), "idempotency-key-reused")
            val differentPath = post("/v1/test/escrows/${UUID.randomUUID()}/cancel", key = key)
            assertEquals(422, differentPath.statusCode())
            assertEquals(1, escrowsCreated())
        }

        @Test
        fun `different keys are different requests`() {
            assertEquals(201, create(key()).statusCode())
            assertEquals(201, create(key()).statusCode())
            assertEquals(2, escrowsCreated())
        }

        @Test
        fun `keys are the caller's own, so another user's request with the same key runs on its own`() {
            val key = key()
            assertEquals(201, create(key).statusCode())
            val other =
                post("/v1/test/escrows", """{"tag":"$tag","amount":"5000.00","failAfterCreate":false}""", key, TestTokens.customer())
            assertEquals(201, other.statusCode())
            assertTrue(other.headers().firstValue("Idempotent-Replayed").isEmpty, "not replayed from someone else's request")
            assertEquals(2, escrowsCreated())
        }

        @Test
        fun `ten concurrent requests with one key run once and all get the same response`() {
            val key = key()
            val start = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(10)
            val responses =
                try {
                    val futures = List(10) { pool.submit(Callable { start.await().let { create(key) } }) }
                    start.countDown()
                    futures.map { it.get() }
                } finally {
                    pool.shutdownNow()
                }
            assertTrue(responses.all { it.statusCode() == 201 })
            assertEquals(1, responses.map { it.body() }.toSet().size)
            assertEquals(9, responses.count { it.headers().firstValue(IdempotencyFilter.REPLAYED).isPresent })
            assertEquals(1, escrowsCreated())
        }

        @Test
        fun `a request that fails after changing data leaves no trace and can be retried with the same key`() {
            val key = key()
            val failed = create(key, failAfterCreate = true)
            assertEquals(500, failed.statusCode())
            assertEquals(0, escrowsCreated(), "the escrow created before the failure was rolled back")
            assertEquals(0, stored(key))

            val retry = create(key)
            assertEquals(201, retry.statusCode())
            assertTrue(retry.headers().firstValue(IdempotencyFilter.REPLAYED).isEmpty)
            assertEquals(1, escrowsCreated())
        }

        @Test
        fun `error responses are not stored, successful ones are`() {
            val id = idOf(create(key()))
            val cancelKey = key()
            assertEquals(200, post("/v1/test/escrows/$id/cancel", key = cancelKey).statusCode())
            val replayed = post("/v1/test/escrows/$id/cancel", key = cancelKey)
            assertEquals(200, replayed.statusCode())
            assertEquals("true", replayed.headers().firstValue(IdempotencyFilter.REPLAYED).get())

            val illegalKey = key()
            assertEquals(409, post("/v1/test/escrows/$id/cancel", key = illegalKey).statusCode())
            val again = post("/v1/test/escrows/$id/cancel", key = illegalKey)
            assertEquals(409, again.statusCode())
            assertTrue(again.headers().firstValue(IdempotencyFilter.REPLAYED).isEmpty, "a refusal is re-evaluated, not replayed")
            assertEquals(0, stored(illegalKey))
        }

        @Test
        fun `reads need no key`() {
            val id = idOf(create(key()))
            val response =
                http.send(
                    HttpRequest
                        .newBuilder(
                            URI("http://localhost:$port/v1/test/escrows/$id"),
                        ).header("Authorization", "Bearer $caller")
                        .build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
            assertEquals(200, response.statusCode())
            assertContains(response.body(), "DRAFT")
        }

        @Test
        fun `an expired key is forgotten, and expired keys are cleaned up`() {
            val key = key()
            insertExpired(key)
            val response = create(key)
            assertEquals(201, response.statusCode(), "the expired response was not replayed, so a different body is fine")
            assertTrue(response.headers().firstValue(IdempotencyFilter.REPLAYED).isEmpty)
            assertEquals(1, escrowsCreated())

            val other = key()
            insertExpired(other)
            assertTrue(IdempotencyKeyCleanupJob(jdbc).run() >= 1)
            assertEquals(0, stored(other))
            assertEquals(1, stored(key), "the live key is kept")
        }

        @Test
        fun `the database keeps stored responses immutable until they expire`() {
            val key = key()
            create(key)
            for ((sql, expected) in listOf(
                "UPDATE api_idempotency_keys SET response_status = 200 WHERE idempotency_key = :key" to "immutable",
                "DELETE FROM api_idempotency_keys WHERE idempotency_key = :key" to "has not expired",
            )) {
                val error = assertFails { tx.executeWithoutResult { jdbc.sql(sql).param("key", key).update() } }
                assertContains(generateSequence(error) { it.cause }.mapNotNull { it.message }.joinToString(" | "), expected)
            }
            assertRejectedInsert(status = 500)
        }

        private fun insertExpired(key: String) {
            jdbc
                .sql(
                    """
                    INSERT INTO api_idempotency_keys (scope, idempotency_key, request_hash, response_status, response_body,
                                                      created_at, expires_at)
                    VALUES ('anonymous', :key, repeat('0', 64), 201, '\x7b7d', :created, :expires)
                    """.trimIndent(),
                ).param("key", key)
                .param("created", Timestamp.from(Instant.now().minus(2, ChronoUnit.DAYS)))
                .param("expires", Timestamp.from(Instant.now().minus(1, ChronoUnit.DAYS)))
                .update()
        }

        /** Only successful responses may be stored. */
        private fun assertRejectedInsert(status: Int) {
            assertFails {
                jdbc
                    .sql(
                        """
                        INSERT INTO api_idempotency_keys (scope, idempotency_key, request_hash, response_status, response_body, expires_at)
                        VALUES ('anonymous', :key, repeat('0', 64), :status, '\x7b7d', now() + interval '1 day')
                        """.trimIndent(),
                    ).param("key", key())
                    .param("status", status)
                    .update()
            }
        }
    }
