package et.escrow.payments

import et.escrow.audit.AuditTrail
import et.escrow.shared.Ids
import et.escrow.shared.Money
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/**
 * Payment intents: the record of every attempt to pay money out of an escrow.
 *
 * Every status change goes through [move], which locks the intent row, checks the transition, writes the new status
 * (the database re-checks the transition, the version and that terms never change) and appends an audit event, all in
 * the caller's transaction. Nothing here calls a provider; the payout worker does that between these steps.
 */
@Service
class PaymentIntents(
    private val jdbc: JdbcClient,
    private val ids: Ids,
    private val providers: PaymentProviders,
    private val audit: AuditTrail,
) {
    /**
     * Creates the PENDING payout intent for ([NewPayout.escrowId], [NewPayout.kind]), or returns the one that is already
     * live or succeeded. Safe to repeat and to race: the database allows only one. A live intent with different terms
     * is a conflict; a new intent can only follow a FAILED one.
     */
    @Transactional
    fun createPayout(
        payout: NewPayout,
        actor: String,
    ): PaymentIntent {
        val provider = providers.get(payout.provider)
        if (!provider.capabilities.canPayOut(payout.destination, payout.amount)) {
            throw ProviderCannotPayException(payout.provider, payout.destination, payout.amount)
        }
        val id = ids.next()
        val returning = payout.kind == PayoutKind.RETURN
        val conflict =
            if (returning) {
                "(receipt_transaction_id) WHERE kind = 'RETURN' AND status <> 'FAILED'"
            } else {
                "(escrow_id, kind) WHERE status <> 'FAILED'"
            }
        val inserted =
            jdbc
                .sql(
                    """
                    INSERT INTO payment_intents
                        (id, escrow_id, receipt_transaction_id, kind, amount, provider, destination, status, created_by)
                    VALUES (:id, :escrow, :receipt, :kind, :amount, :provider, :destination, 'PENDING', :createdBy)
                    ON CONFLICT $conflict DO NOTHING
                    """.trimIndent(),
                ).param("id", id)
                .param("escrow", payout.escrowId)
                .param("receipt", payout.receiptTransactionId)
                .param("kind", payout.kind.name)
                .param("amount", payout.amount.centimes)
                .param("provider", payout.provider)
                .param("destination", payout.destination.value)
                .param("createdBy", actor)
                .update()
        if (inserted == 0) {
            val owner: Any = payout.escrowId ?: "receipt ${payout.receiptTransactionId}"
            val live =
                (if (returning) liveReturn(payout.receiptTransactionId!!) else findLive(payout.escrowId!!, payout.kind))
                    ?: error("live ${payout.kind} intent for $owner vanished")
            if (live.amount != payout.amount || live.provider != payout.provider || live.destination != payout.destination) {
                throw PayoutConflictException(owner, payout.kind)
            }
            return live
        }
        val intent = find(id)
        audit.record(ENTITY, id.toString(), actor, "CREATED", after = snapshot(intent))
        return intent
    }

    @Transactional(readOnly = true)
    fun find(id: UUID): PaymentIntent =
        jdbc
            .sql("SELECT * FROM payment_intents WHERE id = :id")
            .param("id", id)
            .query { rs, _ -> rs.toIntent() }
            .optional()
            .orElseThrow { PaymentIntentNotFoundException(id) }

    /** The intent for ([escrowId], [kind]) that is not FAILED, if any. There is at most one. */
    @Transactional(readOnly = true)
    fun findLive(
        escrowId: UUID,
        kind: PayoutKind,
    ): PaymentIntent? =
        jdbc
            .sql("SELECT * FROM payment_intents WHERE escrow_id = :escrow AND kind = :kind AND status <> 'FAILED'")
            .param("escrow", escrowId)
            .param("kind", kind.name)
            .query { rs, _ -> rs.toIntent() }
            .optional()
            .orElse(null)

    /** The RETURN of [transactionId] that is not FAILED, if any. There is at most one. */
    @Transactional(readOnly = true)
    fun liveReturn(transactionId: String): PaymentIntent? =
        jdbc
            .sql("SELECT * FROM payment_intents WHERE receipt_transaction_id = :txn AND kind = 'RETURN' AND status <> 'FAILED'")
            .param("txn", transactionId)
            .query { rs, _ -> rs.toIntent() }
            .optional()
            .orElse(null)

    /** Every RETURN, newest first, at most [limit]. */
    @Transactional(readOnly = true)
    fun returns(limit: Int): List<PaymentIntent> =
        jdbc
            .sql("SELECT * FROM payment_intents WHERE kind = 'RETURN' ORDER BY created_at DESC, id LIMIT :limit")
            .param("limit", limit)
            .query { rs, _ -> rs.toIntent() }
            .list()

    /** Locks the oldest PENDING RETURN not in [skipped] (SKIP LOCKED: parallel workers never take the same one). */
    @Transactional(propagation = Propagation.MANDATORY)
    fun claimPendingReturn(skipped: Set<UUID>): PaymentIntent? =
        jdbc
            .sql(
                """
                SELECT * FROM payment_intents
                WHERE kind = 'RETURN' AND status = 'PENDING' AND id NOT IN (:skipped)
                ORDER BY created_at, id
                LIMIT 1
                FOR UPDATE SKIP LOCKED
                """.trimIndent(),
            ).param("skipped", skipped + NONE)
            .query { rs, _ -> rs.toIntent() }
            .optional()
            .orElse(null)

    /** Every intent for [escrowId], oldest first. */
    @Transactional(readOnly = true)
    fun forEscrow(escrowId: UUID): List<PaymentIntent> =
        jdbc
            .sql("SELECT * FROM payment_intents WHERE escrow_id = :escrow ORDER BY created_at, id")
            .param("escrow", escrowId)
            .query { rs, _ -> rs.toIntent() }
            .list()

    /**
     * PENDING → SUBMITTED. Commit this before calling the provider: if the process dies during the call, the intent is
     * visibly in flight and nothing will submit it again. Only one caller can win; the rest get
     * [IllegalIntentTransitionException] and must not call the provider.
     */
    @Transactional
    fun markSubmitted(
        id: UUID,
        actor: String,
    ): PaymentIntent = move(lock(id), IntentStatus.SUBMITTED, actor)

    /** SUBMITTED → UNKNOWN: the provider call threw, so nobody knows whether money moved. */
    @Transactional
    fun markUnknown(
        id: UUID,
        actor: String,
        reason: String,
    ): PaymentIntent = move(lock(id), IntentStatus.UNKNOWN, actor, mapOf("reason" to reason))

    /** PENDING → FAILED: withdrawn before it was ever sent, so nothing can have been paid. */
    @Transactional
    fun withdraw(
        id: UUID,
        actor: String,
        reason: String,
    ): PaymentIntent {
        val intent = lock(id)
        if (intent.status != IntentStatus.PENDING) throw IllegalIntentTransitionException(id, intent.status, IntentStatus.FAILED)
        return move(intent, IntentStatus.FAILED, actor, mapOf("reason" to reason))
    }

    /**
     * Applies what the provider reported for a SUBMITTED or UNKNOWN intent, from a submission or a lookup.
     *
     * SUCCEEDED and FAILED end the intent. PENDING records the provider's reference and leaves the status alone.
     * NOT_FOUND changes nothing: a missing record is not proof that nothing was paid.
     */
    @Transactional
    fun recordProviderResult(
        id: UUID,
        result: ProviderResult,
        actor: String,
    ): PaymentIntent {
        val intent = lock(id)
        val to =
            when (result.status) {
                ProviderStatus.SUCCEEDED -> IntentStatus.SUCCEEDED
                ProviderStatus.FAILED -> IntentStatus.FAILED
                ProviderStatus.PENDING, ProviderStatus.NOT_FOUND -> intent.status
            }
        if (intent.status != IntentStatus.SUBMITTED && intent.status != IntentStatus.UNKNOWN) {
            throw IllegalIntentTransitionException(id, intent.status, to)
        }
        // Once we have lost track of a payout, a provider's FAILED is not enough: see markNotExecuted.
        if (intent.status == IntentStatus.UNKNOWN &&
            to == IntentStatus.FAILED
        ) {
            throw IllegalIntentTransitionException(id, intent.status, to)
        }
        val reference = result.providerReference ?: intent.providerReference
        if (intent.providerReference != null && reference != intent.providerReference) throw ProviderReferenceConflictException(id)
        if (to == intent.status && reference == intent.providerReference) return intent
        val details = listOfNotNull(result.detail?.let { "detail" to it }).toMap()
        return move(intent, to, actor, details, reference)
    }

    /**
     * UNKNOWN → FAILED: a second operator approved [approvalId] on recorded evidence that the payout was not made. The
     * database accepts this only with an APPROVED PAYOUT_NOT_EXECUTED request for this intent, used once.
     */
    @Transactional
    fun markNotExecuted(
        id: UUID,
        approvalId: UUID,
        actor: String,
        evidence: String,
    ): PaymentIntent {
        val intent = lock(id)
        if (intent.status != IntentStatus.UNKNOWN) throw IllegalIntentTransitionException(id, intent.status, IntentStatus.FAILED)
        return move(
            intent,
            IntentStatus.FAILED,
            actor,
            mapOf("evidence" to evidence, "approvalId" to approvalId.toString()),
            approval = approvalId,
        )
    }

    private fun move(
        intent: PaymentIntent,
        to: IntentStatus,
        actor: String,
        details: Map<String, String> = emptyMap(),
        providerReference: String? = intent.providerReference,
        approval: UUID? = null,
    ): PaymentIntent {
        val recordingReference = to == intent.status && providerReference != intent.providerReference
        if (!recordingReference && !IntentTransitions.allowed(intent.status, to)) {
            throw IllegalIntentTransitionException(intent.id, intent.status, to)
        }
        val updated =
            jdbc
                .sql(
                    """
                    UPDATE payment_intents SET status = :to, provider_reference = :reference, version = version + 1,
                           resolved_by_approval = coalesce(CAST(:approval AS uuid), resolved_by_approval)
                    WHERE id = :id AND version = :version
                    """.trimIndent(),
                ).param("to", to.name)
                .param("reference", providerReference)
                .param("approval", approval)
                .param("id", intent.id)
                .param("version", intent.version)
                .update()
        check(updated == 1) { "payment intent ${intent.id} changed concurrently despite the row lock" }
        val after = find(intent.id)
        audit.record(
            ENTITY,
            intent.id.toString(),
            actor,
            if (recordingReference) "REFERENCE_RECORDED" else to.name,
            before = mapOf("status" to intent.status.name, "version" to intent.version),
            after = snapshot(after) + details,
        )
        return after
    }

    /**
     * Intents whose outcome must be established by lookup: every UNKNOWN one, and SUBMITTED ones not updated since
     * [staleBefore] (the process that submitted them may have died before recording the answer). Oldest first.
     */
    @Transactional(readOnly = true)
    fun awaitingResolution(
        staleBefore: Instant,
        limit: Int,
    ): List<PaymentIntent> =
        jdbc
            .sql(
                """
                SELECT * FROM payment_intents
                WHERE status = 'UNKNOWN' OR (status = 'SUBMITTED' AND updated_at < :staleBefore)
                ORDER BY updated_at
                LIMIT :limit
                """.trimIndent(),
            ).param("staleBefore", Timestamp.from(staleBefore))
            .param("limit", limit)
            .query { rs, _ -> rs.toIntent() }
            .list()

    /** Takes the row lock that serialises every change to one intent. Concurrent callers queue here. */
    internal fun lock(id: UUID): PaymentIntent {
        jdbc
            .sql("SELECT id FROM payment_intents WHERE id = :id FOR UPDATE")
            .param("id", id)
            .query(UUID::class.java)
            .optional()
            .orElseThrow { PaymentIntentNotFoundException(id) }
        return find(id)
    }

    /** Audit view of an intent. The destination is left out: it holds a phone or account number. */
    private fun snapshot(intent: PaymentIntent) =
        buildMap<String, Any> {
            intent.escrowId?.let { put("escrowId", it.toString()) }
            intent.receiptTransactionId?.let { put("receiptTransactionId", it) }
            put("kind", intent.kind.name)
            put("amount", intent.amount.toPlainString())
            put("provider", intent.provider)
            put("status", intent.status.name)
            put("version", intent.version)
            intent.providerReference?.let { put("providerReference", it) }
        }

    private fun ResultSet.toIntent() =
        PaymentIntent(
            id = getObject("id", UUID::class.java),
            escrowId = getObject("escrow_id", UUID::class.java),
            kind = PayoutKind.valueOf(getString("kind")),
            amount = Money.ofCentimes(getLong("amount")),
            provider = getString("provider"),
            destination = PayoutDestination(getString("destination")),
            status = IntentStatus.valueOf(getString("status")),
            providerReference = getString("provider_reference"),
            version = getLong("version"),
            createdAt = getTimestamp("created_at").toInstant(),
            submittedAt = getTimestamp("submitted_at")?.toInstant(),
            completedAt = getTimestamp("completed_at")?.toInstant(),
            receiptTransactionId = getString("receipt_transaction_id"),
        )

    companion object {
        const val ENTITY = "payment_intent"

        /** Keeps `NOT IN (:skipped)` valid when nothing is skipped. */
        private val NONE = UUID(0, 0)
    }
}
