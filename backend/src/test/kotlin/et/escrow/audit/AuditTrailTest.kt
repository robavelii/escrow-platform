package et.escrow.audit

import et.escrow.TestcontainersConfiguration
import et.escrow.shared.Ids
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@SpringBootTest(properties = ["audit.anchors.enabled=false", "ledger.snapshots.enabled=false"])
@Import(TestcontainersConfiguration::class)
class AuditTrailTest
    @Autowired
    constructor(
        private val audit: AuditTrail,
        private val jdbc: JdbcClient,
        private val tx: TransactionTemplate,
    ) {
        private val entity = Ids.newId().toString()

        private fun recordThree() {
            audit.record("escrow", entity, "user:buyer", "CREATED", after = mapOf("state" to "DRAFT"))
            audit.record("escrow", entity, "user:seller", "ACCEPTED", mapOf("state" to "DRAFT"), mapOf("state" to "AWAITING_DEPOSIT"))
            audit.record("escrow", entity, "system", "FUNDED", mapOf("state" to "AWAITING_DEPOSIT"), mapOf("state" to "FUNDED"), "corr-1")
        }

        /** Simulates someone with database superuser rights bypassing the append-only triggers. */
        private fun tamper(sql: String) =
            tx.executeWithoutResult {
                jdbc.sql("SET LOCAL session_replication_role = replica").update()
                jdbc.sql(sql).param("entity", entity).update()
            }

        private fun assertRejected(
            expected: String,
            block: () -> Unit,
        ) {
            val error = assertFails { tx.executeWithoutResult { block() } }
            assertContains(generateSequence(error) { it.cause }.mapNotNull { it.message }.joinToString(" | "), expected)
        }

        @Test
        fun `events form a linked chain assigned by the database`() {
            recordThree()
            val history = audit.history("escrow", entity)
            assertEquals(listOf(1L, 2L, 3L), history.map { it.seq })
            assertEquals(listOf("CREATED", "ACCEPTED", "FUNDED"), history.map { it.action })
            assertEquals("corr-1", history.last().correlationId)
            assertContains(history.last().afterState!!, "FUNDED")
            assertTrue(audit.verifyChain("escrow", entity).intact)
        }

        @Test
        fun `each entity has its own chain`() {
            val other = Ids.newId().toString()
            audit.record("escrow", entity, "system", "CREATED")
            audit.record("escrow", other, "system", "CREATED")
            assertEquals(1, audit.history("escrow", other).single().seq)
            assertTrue(audit.verifyChain("escrow", other).intact)
        }

        @Test
        fun `concurrent appends to one entity produce a gapless intact chain`() {
            val pool = Executors.newFixedThreadPool(10)
            try {
                pool
                    .invokeAll(
                        List(40) { i ->
                            Callable {
                                audit.record("escrow", entity, "system", "TICK", after = mapOf("i" to i))
                            }
                        },
                    ).forEach { it.get() }
            } finally {
                pool.shutdownNow()
            }
            assertEquals((1L..40L).toList(), audit.history("escrow", entity).map { it.seq })
            assertTrue(audit.verifyChain("escrow", entity).intact)
        }

        @Test
        fun `events and chain heads cannot be modified through normal access`() {
            recordThree()
            assertRejected(
                "append-only",
            ) { jdbc.sql("UPDATE audit_events SET actor = 'x' WHERE entity_id = :e").param("e", entity).update() }
            assertRejected("append-only") { jdbc.sql("DELETE FROM audit_events WHERE entity_id = :e").param("e", entity).update() }
            assertRejected("append-only") { jdbc.sql("TRUNCATE audit_events").update() }
            assertRejected("maintained by the audit trail only") {
                jdbc.sql("UPDATE audit_chain_heads SET last_seq = 99 WHERE entity_id = :e").param("e", entity).update()
            }
            assertRejected("maintained by the audit trail only") {
                jdbc.sql("DELETE FROM audit_chain_heads WHERE entity_id = :e").param("e", entity).update()
            }
        }

        @Test
        fun `a caller cannot choose the sequence or hash`() {
            jdbc
                .sql(
                    """
                    INSERT INTO audit_events (id, entity_type, entity_id, seq, actor, action, prev_hash, hash)
                    VALUES (:id, 'escrow', :e, 42, 'system', 'FORGED', :fake, :fake)
                    """.trimIndent(),
                ).param("id", Ids.newId())
                .param("e", entity)
                .param("fake", "f".repeat(64))
                .update()
            val event = audit.history("escrow", entity).single()
            assertEquals(1, event.seq)
            assertTrue(audit.verifyChain("escrow", entity).intact)
        }

        @Test
        fun `editing an event's content is detected`() {
            recordThree()
            tamper("UPDATE audit_events SET after_state = '{\"state\": \"RELEASED\"}' WHERE entity_id = :entity AND seq = 2")
            val result = audit.verifyChain("escrow", entity)
            assertContains(result.problems.joinToString(), "event 2 content does not match its hash")
        }

        @Test
        fun `deleting an event is detected, including the newest one`() {
            recordThree()
            tamper("DELETE FROM audit_events WHERE entity_id = :entity AND seq = 2")
            assertContains(audit.verifyChain("escrow", entity).problems.joinToString(), "missing or reordered")

            val other = Ids.newId().toString()
            audit.record("escrow", other, "system", "CREATED")
            audit.record("escrow", other, "system", "FUNDED")
            tx.executeWithoutResult {
                jdbc.sql("SET LOCAL session_replication_role = replica").update()
                jdbc.sql("DELETE FROM audit_events WHERE entity_id = :e AND seq = 2").param("e", other).update()
            }
            assertContains(audit.verifyChain("escrow", other).problems.joinToString(), "chain head expects 2 events, found 1")
        }

        @Test
        fun `reordering events is detected`() {
            recordThree()
            // Swap events 1 and 2 in three steps; a single statement would collide on the unique (entity, seq) key.
            tamper("UPDATE audit_events SET seq = -1 WHERE entity_id = :entity AND seq = 1")
            tamper("UPDATE audit_events SET seq = 1 WHERE entity_id = :entity AND seq = 2")
            tamper("UPDATE audit_events SET seq = 2 WHERE entity_id = :entity AND seq = -1")
            assertTrue(audit.verifyChain("escrow", entity).problems.isNotEmpty())
            assertTrue(audit.verifyAllChains().any { it.entityId == entity })
        }

        @Test
        fun `anchors cover new events and detect a fully recomputed chain`() {
            recordThree()
            val anchor = assertNotNull(audit.anchor())
            assertTrue(anchor.leafCount >= 3)
            assertEquals(emptyList(), audit.verifyAnchors().filter { it.contains(anchor.id.toString()) })

            // Rewrite an event and recompute its own hash so the per-event check alone would pass for that row.
            tamper(
                """
                UPDATE audit_events SET actor = 'attacker',
                    hash = audit_event_hash(prev_hash, entity_type, entity_id, seq, 'attacker', action,
                                            before_state, after_state, correlation_id, occurred_at)
                WHERE entity_id = :entity AND seq = 3
                """.trimIndent(),
            )
            assertContains(audit.verifyAnchors().joinToString(), "Merkle root no longer matches")
            assertRejected("append-only") { jdbc.sql("DELETE FROM audit_anchors WHERE id = :id").param("id", anchor.id).update() }
        }
    }
