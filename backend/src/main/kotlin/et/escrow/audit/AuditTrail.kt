package et.escrow.audit

import et.escrow.shared.Ids
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.json.JsonMapper
import java.sql.ResultSet
import java.util.UUID

/**
 * Append-only, hash-chained record of who did what to which entity.
 *
 * The database assigns each event's position and hash (see V3 migration), so the application cannot forge a
 * chain; this service records events and independently re-verifies chains and Merkle anchors.
 */
@Service
class AuditTrail(
    private val jdbc: JdbcClient,
    private val ids: Ids,
    private val json: JsonMapper,
) {
    /**
     * Appends an event to the chain of ([entityType], [entityId]). Runs in the caller's transaction, so the event
     * commits or rolls back together with the change it describes.
     */
    @Transactional
    fun record(
        entityType: String,
        entityId: String,
        actor: String,
        action: String,
        before: Any? = null,
        after: Any? = null,
        correlationId: String? = null,
    ): AuditEvent {
        val id = ids.next()
        jdbc
            .sql(
                """
                INSERT INTO audit_events (id, entity_type, entity_id, seq, actor, action, before_state, after_state,
                                          correlation_id, prev_hash, hash)
                VALUES (:id, :type, :entity, 0, :actor, :action, CAST(:before AS jsonb), CAST(:after AS jsonb),
                        :correlation, '', '')
                """.trimIndent(),
            ).param("id", id)
            .param("type", entityType)
            .param("entity", entityId)
            .param("actor", actor)
            .param("action", action)
            .param("before", before?.let(json::writeValueAsString))
            .param("after", after?.let(json::writeValueAsString))
            .param("correlation", correlationId)
            .update()
        return jdbc
            .sql("SELECT * FROM audit_events WHERE id = :id")
            .param("id", id)
            .query { rs, _ -> rs.toEvent() }
            .single()
    }

    @Transactional(readOnly = true)
    fun history(
        entityType: String,
        entityId: String,
    ): List<AuditEvent> =
        jdbc
            .sql("SELECT * FROM audit_events WHERE entity_type = :type AND entity_id = :entity ORDER BY seq")
            .param("type", entityType)
            .param("entity", entityId)
            .query { rs, _ -> rs.toEvent() }
            .list()

    /** Re-derives every hash in the chain from the stored fields and checks sequence, links and chain head. */
    @Transactional(readOnly = true)
    fun verifyChain(
        entityType: String,
        entityId: String,
    ): ChainVerification {
        data class Row(
            val seq: Long,
            val prevHash: String,
            val hash: String,
            val expected: String,
        )
        val rows =
            jdbc
                .sql(
                    """
                    SELECT seq, prev_hash, hash,
                           audit_event_hash(prev_hash, entity_type, entity_id, seq, actor, action,
                                            before_state, after_state, correlation_id, occurred_at) AS expected
                    FROM audit_events WHERE entity_type = :type AND entity_id = :entity ORDER BY seq
                    """.trimIndent(),
                ).param("type", entityType)
                .param("entity", entityId)
                .query { rs, _ -> Row(rs.getLong("seq"), rs.getString("prev_hash"), rs.getString("hash"), rs.getString("expected")) }
                .list()
        val head =
            jdbc
                .sql("SELECT last_seq, last_hash FROM audit_chain_heads WHERE entity_type = :type AND entity_id = :entity")
                .param("type", entityType)
                .param("entity", entityId)
                .query { rs, _ -> rs.getLong("last_seq") to rs.getString("last_hash") }
                .optional()
                .orElse(null)

        val problems = mutableListOf<String>()
        var previousHash = GENESIS
        rows.forEachIndexed { index, row ->
            val expectedSeq = index + 1L
            if (row.seq != expectedSeq) problems += "event at position $expectedSeq has seq ${row.seq} (missing or reordered events)"
            if (row.prevHash != previousHash) problems += "event ${row.seq} does not link to the previous event"
            if (row.hash != row.expected) problems += "event ${row.seq} content does not match its hash"
            previousHash = row.hash
        }
        when {
            head == null && rows.isNotEmpty() -> problems += "chain has events but no head"
            head != null && head.first != rows.size.toLong() -> problems += "chain head expects ${head.first} events, found ${rows.size}"
            head != null && rows.isNotEmpty() && head.second != rows.last().hash ->
                problems +=
                    "chain head hash does not match the last event"
        }
        return ChainVerification(entityType, entityId, rows.size, problems)
    }

    /** Verifies every chain. Returns only the broken ones; an empty list means the whole trail is intact. */
    @Transactional(readOnly = true)
    fun verifyAllChains(): List<ChainVerification> =
        jdbc
            .sql(
                """
                SELECT entity_type, entity_id FROM audit_chain_heads
                UNION SELECT DISTINCT entity_type, entity_id FROM audit_events
                """.trimIndent(),
            ).query { rs, _ -> rs.getString(1) to rs.getString(2) }
            .list()
            .map { (type, entity) -> verifyChain(type, entity) }
            .filterNot { it.intact }

    /**
     * Anchors every event recorded since the previous anchor under a single Merkle root.
     *
     * A short SHARE lock on `audit_events` waits for in-flight appends, so no event can later appear inside an
     * anchored range. Returns null when there is nothing new to anchor.
     */
    @Transactional
    fun anchor(lockTimeoutMillis: Long = 2_000): AuditAnchor? {
        jdbc
            .sql("SELECT set_config('lock_timeout', :timeout, true)")
            .param("timeout", "${lockTimeoutMillis}ms")
            .query()
            .singleValue()
        jdbc.sql("LOCK TABLE audit_events IN SHARE MODE").update()
        val from =
            jdbc
                .sql("SELECT coalesce(max(through_seq), 0) + 1 FROM audit_anchors")
                .query(Long::class.java)
                .single()
        val leaves = leavesFrom(from, Long.MAX_VALUE)
        if (leaves.isEmpty()) return null
        val anchor =
            AuditAnchor(
                id = ids.next(),
                fromSeq = from,
                throughSeq = leaves.last().first,
                leafCount = leaves.size,
                merkleRoot = Merkle.root(leaves.map { it.second }),
                createdAt = java.time.Instant.now(),
            )
        jdbc
            .sql(
                """
                INSERT INTO audit_anchors (id, from_seq, through_seq, leaf_count, merkle_root)
                VALUES (:id, :from, :through, :count, :root)
                """.trimIndent(),
            ).param("id", anchor.id)
            .param("from", anchor.fromSeq)
            .param("through", anchor.throughSeq)
            .param("count", anchor.leafCount)
            .param("root", anchor.merkleRoot)
            .update()
        return anchor
    }

    /** Recomputes every anchor's Merkle root from the current events. Returns a description of each mismatch. */
    @Transactional(readOnly = true)
    fun verifyAnchors(): List<String> =
        jdbc
            .sql("SELECT id, from_seq, through_seq, leaf_count, merkle_root FROM audit_anchors ORDER BY from_seq")
            .query { rs, _ -> listOf(rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getInt(4), rs.getString(5)) }
            .list()
            .mapNotNull { (id, from, through, count, root) ->
                val leaves = leavesFrom(from as Long, through as Long)
                when {
                    leaves.size != count -> "anchor $id covered $count events, found ${leaves.size}"
                    Merkle.root(leaves.map { it.second }) != root -> "anchor $id Merkle root no longer matches its events"
                    else -> null
                }
            }

    private fun leavesFrom(
        from: Long,
        through: Long,
    ): List<Pair<Long, String>> =
        jdbc
            .sql("SELECT global_seq, hash FROM audit_events WHERE global_seq BETWEEN :from AND :through ORDER BY global_seq")
            .param("from", from)
            .param("through", through)
            .query { rs, _ -> rs.getLong(1) to rs.getString(2) }
            .list()

    private fun ResultSet.toEvent() =
        AuditEvent(
            id = getObject("id", UUID::class.java),
            entityType = getString("entity_type"),
            entityId = getString("entity_id"),
            seq = getLong("seq"),
            actor = getString("actor"),
            action = getString("action"),
            beforeState = getString("before_state"),
            afterState = getString("after_state"),
            correlationId = getString("correlation_id"),
            occurredAt = getTimestamp("occurred_at").toInstant(),
            hash = getString("hash"),
        )

    companion object {
        val GENESIS: String = "0".repeat(64)
    }
}
