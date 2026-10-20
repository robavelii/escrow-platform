package et.escrow.ops

import et.escrow.audit.AuditTrail
import et.escrow.shared.Ids
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import tools.jackson.core.type.TypeReference
import tools.jackson.databind.json.JsonMapper
import java.sql.ResultSet
import java.util.UUID

/**
 * Maker-checker: one operator requests an action, a different operator approves it, and the action runs in the same
 * transaction as the approval. The database refuses an approval by the requester, and the tables guarded by approvals
 * (flags, limits, payment intents) accept a change only with an approval that grants exactly that change, once.
 */
@Service
class Approvals(
    private val jdbc: JdbcClient,
    private val ids: Ids,
    private val audit: AuditTrail,
    private val json: JsonMapper,
    handlers: List<ApprovalHandler>,
) {
    private val handlers: Map<String, ApprovalHandler> =
        handlers.associateBy { it.action }.also {
            require(it.size == handlers.size) { "more than one approval handler per action: ${handlers.map { h -> h.action }}" }
        }

    @Transactional
    fun request(
        action: String,
        payload: Map<String, Any?>,
        reason: String,
        requestedBy: String,
    ): Approval {
        val handler = handlers[action] ?: throw UnknownApprovalActionException(action)
        handler.validate(payload)
        val id = ids.next()
        jdbc
            .sql(
                """
                INSERT INTO approval_requests (id, action, payload, reason, requested_by, status)
                VALUES (:id, :action, CAST(:payload AS jsonb), :reason, :requestedBy, 'PENDING')
                """.trimIndent(),
            ).param("id", id)
            .param("action", action)
            .param("payload", json.writeValueAsString(payload))
            .param("reason", reason)
            .param("requestedBy", requestedBy)
            .update()
        audit.record(
            ENTITY,
            id.toString(),
            requestedBy,
            "REQUESTED",
            after =
                mapOf(
                    "action" to action,
                    "payload" to payload,
                    "reason" to reason,
                ),
        )
        return find(id)
    }

    /** Approves [id] as [approver] and carries out the action, atomically. The approver must not be the requester. */
    @Transactional
    fun approve(
        id: UUID,
        approver: String,
        note: String? = null,
    ): Approval {
        val pending = lockPending(id)
        if (approver ==
            pending.requestedBy
        ) {
            throw IllegalApprovalException("approval $id needs a second operator; ${pending.requestedBy} requested it")
        }
        val handler = handlers[pending.action] ?: throw UnknownApprovalActionException(pending.action)
        decide(id, ApprovalStatus.APPROVED, approver, note)
        val approved = find(id)
        try {
            handler.execute(approved)
        } catch (e: IllegalArgumentException) {
            throw ApprovalNotApplicableException(id, e.message)
        } catch (e: IllegalStateException) {
            throw ApprovalNotApplicableException(id, e.message)
        }
        audit.record(ENTITY, id.toString(), approver, "APPROVED", after = mapOf("action" to approved.action, "note" to note))
        return approved
    }

    @Transactional
    fun reject(
        id: UUID,
        approver: String,
        note: String,
    ): Approval {
        val pending = lockPending(id)
        if (approver == pending.requestedBy) throw IllegalApprovalException("the requester cannot reject; cancel the request instead")
        decide(id, ApprovalStatus.REJECTED, approver, note)
        audit.record(ENTITY, id.toString(), approver, "REJECTED", after = mapOf("note" to note))
        return find(id)
    }

    @Transactional
    fun cancel(
        id: UUID,
        requester: String,
    ): Approval {
        val pending = lockPending(id)
        if (requester != pending.requestedBy) throw IllegalApprovalException("only ${pending.requestedBy} can cancel approval $id")
        decide(id, ApprovalStatus.CANCELLED, requester, null)
        audit.record(ENTITY, id.toString(), requester, "CANCELLED")
        return find(id)
    }

    @Transactional(readOnly = true)
    fun find(id: UUID): Approval =
        jdbc
            .sql("SELECT * FROM approval_requests WHERE id = :id")
            .param("id", id)
            .query { rs, _ -> rs.toApproval() }
            .optional()
            .orElseThrow { ApprovalNotFoundException(id) }

    /** Requests waiting for a decision, oldest first: the operator console's approval queue. */
    @Transactional(readOnly = true)
    fun pending(): List<Approval> =
        jdbc
            .sql("SELECT * FROM approval_requests WHERE status = 'PENDING' ORDER BY requested_at")
            .query { rs, _ -> rs.toApproval() }
            .list()

    private fun lockPending(id: UUID): Approval {
        jdbc
            .sql("SELECT id FROM approval_requests WHERE id = :id FOR UPDATE")
            .param("id", id)
            .query(UUID::class.java)
            .optional()
            .orElseThrow { ApprovalNotFoundException(id) }
        val approval = find(id)
        if (approval.status != ApprovalStatus.PENDING) throw IllegalApprovalException("approval $id is already ${approval.status}")
        return approval
    }

    private fun decide(
        id: UUID,
        status: ApprovalStatus,
        by: String,
        note: String?,
    ) {
        jdbc
            .sql("UPDATE approval_requests SET status = :status, decided_by = :by, decision_note = :note WHERE id = :id")
            .param("status", status.name)
            .param("by", by)
            .param("note", note)
            .param("id", id)
            .update()
    }

    private fun ResultSet.toApproval() =
        Approval(
            id = getObject("id", UUID::class.java),
            action = getString("action"),
            payload = json.readValue(getString("payload"), PAYLOAD),
            reason = getString("reason"),
            requestedBy = getString("requested_by"),
            requestedAt = getTimestamp("requested_at").toInstant(),
            status = ApprovalStatus.valueOf(getString("status")),
            decidedBy = getString("decided_by"),
            decidedAt = getTimestamp("decided_at")?.toInstant(),
            decisionNote = getString("decision_note"),
        )

    companion object {
        const val ENTITY = "approval"
        private val PAYLOAD = object : TypeReference<Map<String, Any?>>() {}
    }
}
