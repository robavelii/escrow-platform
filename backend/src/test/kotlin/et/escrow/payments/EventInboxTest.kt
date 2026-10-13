package et.escrow.payments

import et.escrow.TestcontainersConfiguration
import et.escrow.audit.AuditTrail
import et.escrow.shared.Ids
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Records every call; does real database work (an audit event) before deciding whether to fail. */
class RecordingHandler(
    private val audit: AuditTrail,
) : InboxHandler {
    override val eventTypes = setOf("test.ok", "test.flaky", "test.broken")
    private val counts = ConcurrentHashMap<String, AtomicInteger>()
    val failuresLeft = ConcurrentHashMap<String, Int>()

    override fun handle(event: InboxEvent) {
        counts.computeIfAbsent(event.dedupeKey) { AtomicInteger() }.incrementAndGet()
        audit.record(ENTITY, event.dedupeKey, "test:handler", "HANDLED")
        when (event.eventType) {
            "test.broken" -> error("handler is broken")
            "test.flaky" ->
                if ((failuresLeft[event.dedupeKey] ?: 0) > 0) {
                    failuresLeft.merge(event.dedupeKey, -1, Int::plus)
                    error("payout not committed yet")
                }
        }
    }

    fun calls(key: String) = counts[key]?.get() ?: 0

    companion object {
        const val ENTITY = "inbox_test"
    }
}

@TestConfiguration(proxyBeanMethods = false)
class RecordingHandlerConfiguration {
    @Bean
    fun recordingHandler(audit: AuditTrail) = RecordingHandler(audit)
}

@SpringBootTest(
    properties = [
        "audit.anchors.enabled=false",
        "ledger.snapshots.enabled=false",
        "escrow.timers.enabled=false",
        "payments.inbox.enabled=false",
        "payments.inbox.max-attempts=3",
        "payments.inbox.base-backoff=PT5S",
        "payments.inbox.max-backoff=PT1M",
    ],
)
@Import(TestcontainersConfiguration::class, RecordingHandlerConfiguration::class)
class EventInboxTest
    @Autowired
    constructor(
        private val inbox: EventInbox,
        private val handler: RecordingHandler,
        private val audit: AuditTrail,
        private val jdbc: JdbcClient,
        private val tx: TransactionTemplate,
    ) {
        private val source = "provider:test"

        private fun key() = "evt_${Ids.newId()}"

        private fun event(
            key: String = key(),
            type: String = "test.ok",
            payload: String = """{"status":"SUCCEEDED","amount":"4950.00"}""",
            signatureValid: Boolean = true,
        ) = InboundEvent(source, key, type, payload, signatureValid)

        private val muchLater get() = Instant.now().plus(1, ChronoUnit.DAYS)

        private fun handled(key: String) = audit.history(RecordingHandler.ENTITY, key)

        private fun rows(key: String) =
            jdbc
                .sql("SELECT count(*) FROM event_inbox WHERE dedupe_key = :key")
                .param("key", key)
                .query(Long::class.java)
                .single()

        private fun assertRejected(
            expected: String,
            block: () -> Unit,
        ) {
            val error = assertFails { tx.executeWithoutResult { block() } }
            assertContains(generateSequence(error) { it.cause }.mapNotNull { it.message }.joinToString(" | "), expected)
        }

        @Test
        fun `a redelivered event is stored once`() {
            val event = event()
            val first = inbox.receive(event)
            assertEquals(InboxStatus.ACCEPTED, first.status)
            assertEquals(InboxReceipt(first.eventId, InboxStatus.DUPLICATE), inbox.receive(event))
            assertEquals(1, rows(event.dedupeKey))
        }

        @Test
        fun `a redelivery with different content is a recorded conflict and the original is kept`() {
            val event = event()
            val original = inbox.receive(event)
            val forged = inbox.receive(event.copy(payload = """{"status":"SUCCEEDED","amount":"9999.00"}"""))
            assertEquals(InboxReceipt(original.eventId, InboxStatus.CONFLICT), forged)
            val kept = inbox.find(original.eventId)!!.payload
            assertContains(kept, "4950.00")
            assertTrue("9999.00" !in kept)
            assertEquals(listOf("CONFLICTING_REDELIVERY"), audit.history(EventInbox.ENTITY, original.eventId.toString()).map { it.action })
            assertEquals(1, rows(event.dedupeKey))
        }

        @Test
        fun `an event with an invalid signature is kept, never processed, and cannot shadow the genuine one`() {
            val key = key()
            val forged = inbox.receive(event(key, signatureValid = false))
            assertEquals(InboxStatus.REJECTED, forged.status)
            assertEquals(InboxOutcome.REJECTED, inbox.find(forged.eventId)!!.outcome)

            val genuine = inbox.receive(event(key))
            assertEquals(InboxStatus.ACCEPTED, genuine.status, "the forged copy did not claim the dedupe key")
            inbox.processDue()
            assertEquals(1, handler.calls(key))
            assertEquals(InboxOutcome.PROCESSED, inbox.find(genuine.eventId)!!.outcome)
            assertEquals(InboxOutcome.REJECTED, inbox.find(forged.eventId)!!.outcome)
        }

        @Test
        fun `an event is handled exactly once, even when redelivered after processing`() {
            val event = event()
            val receipt = inbox.receive(event)
            inbox.processDue()
            assertEquals(InboxOutcome.PROCESSED, inbox.find(receipt.eventId)!!.outcome)
            assertEquals(1, inbox.find(receipt.eventId)!!.attempts)

            assertEquals(InboxStatus.DUPLICATE, inbox.receive(event).status)
            inbox.processDue(asOf = muchLater)
            assertEquals(1, handler.calls(event.dedupeKey))
            assertEquals(1, handled(event.dedupeKey).size)
        }

        @Test
        fun `an event that arrives too early is retried with backoff and a failed attempt leaves no trace`() {
            val event = event(type = "test.flaky")
            handler.failuresLeft[event.dedupeKey] = 2
            val id = inbox.receive(event).eventId
            val start = Instant.now()

            inbox.processDue(asOf = start)
            val first = inbox.find(id)!!
            assertNull(first.outcome)
            assertEquals(1, first.attempts)
            assertContains(first.lastError!!, "payout not committed yet")
            assertTrue(handled(event.dedupeKey).isEmpty(), "the failed attempt's database work was rolled back")

            inbox.processDue(asOf = start.plusSeconds(1))
            assertEquals(1, handler.calls(event.dedupeKey), "not retried before its backoff")

            inbox.processDue(asOf = start.plusSeconds(6))
            assertEquals(2, inbox.find(id)!!.attempts)
            inbox.processDue(asOf = start.plusSeconds(30))
            assertEquals(InboxOutcome.PROCESSED, inbox.find(id)!!.outcome)
            assertEquals(3, handler.calls(event.dedupeKey))
            assertEquals(1, handled(event.dedupeKey).size, "only the successful attempt's work committed")
        }

        @Test
        fun `an event that keeps failing is parked for an operator`() {
            val event = event(type = "test.broken")
            val id = inbox.receive(event).eventId
            repeat(5) { inbox.processDue(asOf = muchLater.plus(Duration.ofHours(it.toLong()))) }
            val parked = inbox.find(id)!!
            assertEquals(InboxOutcome.FAILED, parked.outcome)
            assertEquals(3, parked.attempts)
            assertEquals(3, handler.calls(event.dedupeKey), "stops at the maximum")
            assertTrue(handled(event.dedupeKey).isEmpty())
        }

        @Test
        fun `an event nobody handles is ignored`() {
            val id = inbox.receive(event(type = "test.unhandled")).eventId
            inbox.processDue()
            assertEquals(InboxOutcome.IGNORED, inbox.find(id)!!.outcome)
        }

        @Test
        fun `twenty concurrent deliveries of one event store it once`() {
            val event = event()
            val start = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(20)
            val receipts =
                try {
                    val futures = List(20) { pool.submit(Callable { start.await().let { inbox.receive(event) } }) }
                    start.countDown()
                    futures.map { it.get() }
                } finally {
                    pool.shutdownNow()
                }
            assertEquals(1, receipts.count { it.status == InboxStatus.ACCEPTED })
            assertEquals(19, receipts.count { it.status == InboxStatus.DUPLICATE })
            assertEquals(1, receipts.map { it.eventId }.toSet().size)
            assertEquals(1, rows(event.dedupeKey))
        }

        @Test
        fun `parallel processors handle each event exactly once`() {
            val events = List(40) { event() }
            events.forEach { inbox.receive(it) }
            val pool = Executors.newFixedThreadPool(4)
            try {
                pool.invokeAll(List(4) { Callable { inbox.processDue(batchSize = 1_000) } }).forEach { it.get() }
            } finally {
                pool.shutdownNow()
            }
            for (event in events) {
                assertEquals(1, handler.calls(event.dedupeKey))
                assertEquals(1, handled(event.dedupeKey).size)
            }
        }

        @Test
        fun `backoff doubles from the base up to the cap`() {
            assertEquals(
                listOf(5L, 10L, 20L, 40L, 60L, 60L).map(Duration::ofSeconds),
                (1..6).map { inbox.backoff(it) },
            )
            assertEquals(Duration.ofMinutes(1), inbox.backoff(1_000))
        }

        @Test
        fun `the database keeps received events immutable and finished once`() {
            val id = inbox.receive(event()).eventId
            assertRejected("a received event is immutable") {
                jdbc.sql("UPDATE event_inbox SET payload = '{}' WHERE id = :id").param("id", id).update()
            }
            assertRejected("never deleted") { jdbc.sql("DELETE FROM event_inbox WHERE id = :id").param("id", id).update() }
            assertRejected("append-only") { jdbc.sql("TRUNCATE event_inbox").update() }
            assertRejected("attempts cannot go down") {
                jdbc.sql("UPDATE event_inbox SET attempts = -1 WHERE id = :id").param("id", id).update()
            }

            inbox.processDue()
            assertRejected("already finished") {
                jdbc.sql("UPDATE event_inbox SET processed_at = NULL, outcome = NULL WHERE id = :id").param("id", id).update()
            }

            val forged = inbox.receive(event(signatureValid = false)).eventId
            assertRejected("already finished") {
                jdbc.sql("UPDATE event_inbox SET outcome = 'PROCESSED' WHERE id = :id").param("id", forged).update()
            }
            assertRejected("event_inbox_invalid_only_rejected") {
                jdbc
                    .sql(
                        """
                        INSERT INTO event_inbox (id, source, dedupe_key, event_type, payload, payload_hash, signature_valid,
                                                 processed_at, outcome)
                        VALUES (:id, 'provider:test', 'k', 'test.ok', '{}', repeat('0', 64), false, now(), 'PROCESSED')
                        """.trimIndent(),
                    ).param("id", UUID.randomUUID())
                    .update()
            }
        }

        @Test
        fun `malformed events are refused before they reach the database`() {
            for (bad in listOf("Provider:x", "provider", "provider:", "provider:has space")) {
                assertFails(bad) { InboundEvent(bad, "k", "test.ok", "{}", true) }
            }
            assertFails { InboundEvent(source, "", "test.ok", "{}", true) }
            assertFails { InboundEvent(source, "k", "Test.OK", "{}", true) }
            assertNotNull(InboundEvent("device:01a2b3c4-d5e6", "TB-ABC123", "sms.credit", "{}", true))
            assertFails { inbox.receive(event(payload = "not json")) }
        }
    }
