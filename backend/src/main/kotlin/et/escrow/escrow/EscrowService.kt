package et.escrow.escrow

import et.escrow.audit.AuditTrail
import et.escrow.ledger.AccountCode
import et.escrow.ledger.AccountType
import et.escrow.ledger.BalanceStrategy
import et.escrow.ledger.JournalRequest
import et.escrow.ledger.LedgerService
import et.escrow.ledger.Posting
import et.escrow.ledger.Side
import et.escrow.ops.Limits
import et.escrow.shared.Ids
import et.escrow.shared.Money
import et.escrow.shared.sum
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.ApplicationEventPublisher
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.json.JsonMapper
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Agreements and the escrow lifecycle.
 *
 * Every state change goes through [transition], which in ONE database transaction: locks the escrow row, checks the
 * transition, posts any ledger entries, writes the new state (the database re-checks the transition and the version),
 * appends an audit event and writes an outbox event. Either all of that commits or none of it does.
 */
@Service
class EscrowService(
    private val jdbc: JdbcClient,
    private val ids: Ids,
    private val ledger: LedgerService,
    private val audit: AuditTrail,
    private val json: JsonMapper,
    private val limits: Limits,
    private val events: ApplicationEventPublisher,
    @param:Value("\${escrow.deposit-window:PT24H}") private val depositWindow: Duration,
) {
    @Transactional
    fun create(
        terms: NewAgreement,
        createdBy: String,
    ): EscrowView {
        limits.checkEscrowAmount(Settlement.of(terms.amount, terms.feeBasisPoints, terms.feePayer).deposit)
        val agreementId = ids.next()
        val escrowId = ids.next()
        jdbc
            .sql(
                """
                INSERT INTO agreements (id, buyer_id, seller_id, amount, fee_bps, fee_payer, description, delivery_deadline,
                                        inspection_hours, terms_version, payout_destination, refund_destination, created_by)
                VALUES (:id, :buyer, :seller, :amount, :fee, :payer, :description, :deadline, :inspection, :terms,
                        :destination, :refundDestination, :createdBy)
                """.trimIndent(),
            ).param("id", agreementId)
            .param("buyer", terms.buyerId)
            .param("seller", terms.sellerId)
            .param("amount", terms.amount.centimes)
            .param("fee", terms.feeBasisPoints)
            .param("payer", terms.feePayer.name)
            .param("description", terms.description)
            .param("deadline", Timestamp.from(terms.deliveryDeadline))
            .param("inspection", terms.inspectionHours)
            .param("terms", terms.termsVersion)
            .param("destination", terms.payoutDestination)
            .param("refundDestination", terms.refundDestination)
            .param("createdBy", createdBy)
            .update()
        jdbc
            .sql("INSERT INTO escrows (id, agreement_id, state) VALUES (:id, :agreement, 'DRAFT')")
            .param("id", escrowId)
            .param("agreement", agreementId)
            .update()
        for (code in listOf(buyerHeld(escrowId), sellerOwed(escrowId), refundOwed(escrowId))) {
            ledger.openAccount(code, AccountType.LIABILITY, BalanceStrategy.RUNNING)
        }
        val view = find(escrowId)
        audit.record(ENTITY, escrowId.toString(), createdBy, "CREATED", after = snapshot(view))
        outbox(view, "EscrowCreated")
        return view
    }

    @Transactional(readOnly = true)
    fun find(escrowId: UUID): EscrowView =
        jdbc
            .sql(
                """
                SELECT e.id, e.reference, e.agreement_id, e.state, e.version, a.buyer_id, a.seller_id, a.amount, a.fee_bps, a.fee_payer,
                       a.payout_destination, a.refund_destination, a.buyer_accepted_at, a.seller_accepted_at,
                       a.delivery_deadline, a.inspection_hours, a.description
                FROM escrows e JOIN agreements a ON a.id = e.agreement_id
                WHERE e.id = :id
                """.trimIndent(),
            ).param("id", escrowId)
            .query { rs, _ -> rs.toView() }
            .optional()
            .orElseThrow { EscrowNotFoundException(escrowId) }

    /** The escrows [actor] is a party to, newest first. */
    @Transactional(readOnly = true)
    fun forParty(
        actor: String,
        limit: Int = 200,
    ): List<EscrowView> =
        jdbc
            .sql(
                """
                SELECT e.id, e.reference, e.agreement_id, e.state, e.version, a.buyer_id, a.seller_id, a.amount, a.fee_bps, a.fee_payer,
                       a.payout_destination, a.refund_destination, a.buyer_accepted_at, a.seller_accepted_at,
                       a.delivery_deadline, a.inspection_hours, a.description
                FROM escrows e JOIN agreements a ON a.id = e.agreement_id
                WHERE a.buyer_id = :actor OR a.seller_id = :actor
                ORDER BY e.id DESC
                LIMIT :limit
                """.trimIndent(),
            ).param("actor", actor)
            .param("limit", limit)
            .query { rs, _ -> rs.toView() }
            .list()

    /** What happened to an escrow, oldest first: each recorded event, who caused it, and the state it left. */
    @Transactional(readOnly = true)
    fun history(escrowId: UUID): List<EscrowHistoryEntry> {
        var state: String? = null
        return audit.history(ENTITY, escrowId.toString()).map { event ->
            state = event.afterState?.let { json.readTree(it)["state"]?.asString() } ?: state
            EscrowHistoryEntry(event.action, state ?: EscrowState.DRAFT.name, event.actor, event.occurredAt)
        }
    }

    /** Records [party]'s acceptance. When both have accepted, the escrow moves to AWAITING_DEPOSIT. Idempotent. */
    @Transactional
    fun accept(
        escrowId: UUID,
        party: Party,
        actor: String,
    ): EscrowView {
        val escrow = lock(escrowId)
        requireParty(escrow, party, actor)
        if (escrow.state != EscrowState.DRAFT) throw IllegalTransitionException(escrowId, escrow.state, EscrowEvent.BOTH_ACCEPTED)
        val column = if (party == Party.BUYER) "buyer_accepted_at" else "seller_accepted_at"
        val changed =
            jdbc
                .sql("UPDATE agreements SET $column = now() WHERE id = :id AND $column IS NULL")
                .param("id", escrow.agreementId)
                .update()
        if (changed == 1) audit.record(ENTITY, escrowId.toString(), actor, "${party.name}_ACCEPTED")
        val updated = find(escrowId)
        return if (updated.buyerAcceptedAt != null && updated.sellerAcceptedAt != null) {
            // Accepting commits us to receiving the deposit, so this is where the global exposure limit applies.
            limits.checkNewExposure(updated.settlement.deposit)
            transition(updated, EscrowEvent.BOTH_ACCEPTED, actor)
        } else {
            updated
        }
    }

    @Transactional
    fun cancel(
        escrowId: UUID,
        actor: String,
    ) = transition(lock(escrowId), EscrowEvent.CANCELLED, actor)

    @Transactional
    fun expireDeposit(
        escrowId: UUID,
        actor: String,
    ) = transition(lock(escrowId), EscrowEvent.DEPOSIT_DEADLINE_PASSED, actor)

    /** A verified deposit of exactly the required amount funds the escrow and is recorded in the ledger. */
    @Transactional
    fun confirmDeposit(
        escrowId: UUID,
        provider: String,
        providerReference: String,
        amount: Money,
        actor: String,
    ): EscrowView {
        val escrow = lock(escrowId)
        if (amount != escrow.settlement.deposit) throw DepositAmountMismatchException(escrow.settlement.deposit, amount)
        return fundDeposit(escrowId, listOf(Posting.debit(providerAccount(provider), amount)), provider, providerReference, actor)
    }

    /**
     * Funds the escrow from [sources]: debits that together make exactly the deposit, credited to the buyer's held
     * account. For a deposit that is not plain cash at the provider, e.g. money first recorded as an unallocated receipt,
     * or a device deposit whose unique amount is a few centimes short of the deposit. The caller opens the accounts.
     */
    @Transactional
    fun fundDeposit(
        escrowId: UUID,
        sources: List<Posting>,
        provider: String,
        providerReference: String,
        actor: String,
    ): EscrowView {
        val escrow = lock(escrowId)
        require(sources.isNotEmpty() && sources.all { it.side == Side.DEBIT }) { "deposit sources must be debits" }
        val total = sources.map { it.amount }.sum()
        if (total != escrow.settlement.deposit) throw DepositAmountMismatchException(escrow.settlement.deposit, total)
        return transition(escrow, EscrowEvent.DEPOSIT_CONFIRMED, actor, mapOf("provider" to provider, "reference" to providerReference)) {
            sources + Posting.credit(buyerHeld(escrowId), total)
        }
    }

    @Transactional
    fun flagDepositMismatch(
        escrowId: UUID,
        actor: String,
        reason: String,
    ) = transition(lock(escrowId), EscrowEvent.DEPOSIT_MISMATCH, actor, mapOf("reason" to reason))

    /** An operator turns down a deposit under review: the escrow is cancelled. Money that did arrive stays unallocated. */
    @Transactional
    fun rejectDeposit(
        escrowId: UUID,
        operator: String,
        reason: String,
    ) = transition(lock(escrowId), EscrowEvent.DEPOSIT_REJECTED, operator, mapOf("reason" to reason))

    @Transactional
    fun markDelivered(
        escrowId: UUID,
        actor: String,
    ): EscrowView {
        val escrow = lock(escrowId)
        requireParty(escrow, Party.SELLER, actor)
        return transition(escrow, EscrowEvent.DELIVERED, actor)
    }

    /** The buyer confirms receipt: the release is authorised and the money moves to the seller's and fee accounts. */
    @Transactional
    fun confirmReceipt(
        escrowId: UUID,
        actor: String,
    ): EscrowView {
        val escrow = lock(escrowId)
        requireParty(escrow, Party.BUYER, actor)
        return transition(escrow, EscrowEvent.RECEIPT_CONFIRMED, actor) { releasePostings(escrow) }
    }

    /** The inspection window closed without a dispute: release on the buyer's behalf. */
    @Transactional
    fun inspectionElapsed(
        escrowId: UUID,
        actor: String,
    ): EscrowView {
        val escrow = lock(escrowId)
        return transition(escrow, EscrowEvent.INSPECTION_ELAPSED, actor) { releasePostings(escrow) }
    }

    @Transactional
    fun openDispute(
        escrowId: UUID,
        actor: String,
        reason: String,
    ): EscrowView {
        val escrow = lock(escrowId)
        if (actor != escrow.buyerId && actor != escrow.sellerId) throw NotAPartyException(actor, escrowId, Party.BUYER)
        return transition(escrow, EscrowEvent.DISPUTE_OPENED, actor, mapOf("reason" to reason))
    }

    @Transactional
    fun resolveDispute(
        escrowId: UUID,
        operator: String,
        releaseToSeller: Boolean,
        note: String,
    ): EscrowView {
        val escrow = lock(escrowId)
        return if (releaseToSeller) {
            transition(escrow, EscrowEvent.RESOLVED_RELEASE, operator, mapOf("note" to note)) { releasePostings(escrow) }
        } else {
            transition(escrow, EscrowEvent.RESOLVED_REFUND, operator, mapOf("note" to note)) { refundPostings(escrow) }
        }
    }

    /** Both parties agreed to cancel after funding, or the seller never delivered: the deposit is owed back. */
    @Transactional
    fun agreeRefund(
        escrowId: UUID,
        actor: String,
        reason: String,
    ): EscrowView {
        val escrow = lock(escrowId)
        return transition(escrow, EscrowEvent.REFUND_AGREED, actor, mapOf("reason" to reason)) { refundPostings(escrow) }
    }

    /**
     * Locks the oldest escrow waiting for money to be paid out, skipping escrows other workers hold and those in
     * [excluding]. A refund is only offered when the agreement names a refund destination. Runs in the caller's
     * transaction, which then owns the escrow until it commits.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun claimAwaitingPayout(excluding: Collection<UUID> = emptyList()): EscrowView? =
        jdbc
            .sql(
                """
                SELECT e.id FROM escrows e JOIN agreements a ON a.id = e.agreement_id
                WHERE (e.state = 'RELEASE_PENDING' OR (e.state = 'REFUND_PENDING' AND a.refund_destination IS NOT NULL))
                  AND e.id NOT IN (:excluding)
                ORDER BY e.updated_at
                LIMIT 1
                FOR UPDATE OF e SKIP LOCKED
                """.trimIndent(),
            ).param("excluding", excluding + NO_ESCROW)
            .query(UUID::class.java)
            .optional()
            .map { find(it) }
            .orElse(null)

    /**
     * The payout [intentId] has been handed to [provider]: RELEASE_PENDING → PAYOUT_IN_FLIGHT or REFUND_PENDING →
     * REFUND_IN_FLIGHT. The amount owed moves to the provider's in-flight clearing account.
     */
    @Transactional
    fun payoutSubmitted(
        escrowId: UUID,
        intentId: UUID,
        provider: String,
        actor: String,
    ): EscrowView {
        val escrow = lock(escrowId)
        val refund = escrow.state == EscrowState.REFUND_PENDING
        val event = if (refund) EscrowEvent.REFUND_SUBMITTED else EscrowEvent.PAYOUT_SUBMITTED
        val (owed, amount) = payoutSource(escrow, refund)
        val inFlight = inFlight(provider)
        return transition(escrow, event, actor, payoutDetails(intentId, provider), payoutKey(escrow, event, intentId)) {
            listOf(Posting.debit(owed, amount), Posting.credit(inFlight, amount))
        }
    }

    /** The provider paid out [intentId]: the escrow is RELEASED or REFUNDED and the money leaves the provider account. */
    @Transactional
    fun payoutConfirmed(
        escrowId: UUID,
        intentId: UUID,
        provider: String,
        providerReference: String,
        actor: String,
    ): EscrowView {
        val escrow = lock(escrowId)
        val refund = escrow.state == EscrowState.REFUND_IN_FLIGHT || escrow.state == EscrowState.REFUND_UNKNOWN
        val event = if (refund) EscrowEvent.REFUND_CONFIRMED else EscrowEvent.PAYOUT_CONFIRMED
        val amount = payoutSource(escrow, refund).second
        val inFlight = inFlight(provider)
        val cash = providerAccount(provider)
        val details = payoutDetails(intentId, provider) + ("reference" to providerReference)
        return transition(escrow, event, actor, details, payoutKey(escrow, event, intentId)) {
            listOf(Posting.debit(inFlight, amount), Posting.credit(cash, amount))
        }
    }

    /** Nobody knows whether [intentId] was paid. The money stays in flight until the outcome is established. */
    @Transactional
    fun payoutOutcomeUnknown(
        escrowId: UUID,
        intentId: UUID,
        provider: String,
        actor: String,
        reason: String,
    ): EscrowView {
        val escrow = lock(escrowId)
        val event =
            if (escrow.state ==
                EscrowState.REFUND_IN_FLIGHT
            ) {
                EscrowEvent.REFUND_OUTCOME_UNKNOWN
            } else {
                EscrowEvent.PAYOUT_OUTCOME_UNKNOWN
            }
        return transition(escrow, event, actor, payoutDetails(intentId, provider) + ("reason" to reason))
    }

    /**
     * The provider guarantees [intentId] was not paid: the in-flight amount is owed again and the escrow returns to
     * RELEASE_PENDING or REFUND_PENDING, ready for a new attempt.
     */
    @Transactional
    fun payoutFailed(
        escrowId: UUID,
        intentId: UUID,
        provider: String,
        actor: String,
        reason: String,
    ): EscrowView {
        val escrow = lock(escrowId)
        val refund = escrow.state == EscrowState.REFUND_IN_FLIGHT || escrow.state == EscrowState.REFUND_UNKNOWN
        val event = if (refund) EscrowEvent.REFUND_FAILED else EscrowEvent.PAYOUT_FAILED
        val (owed, amount) = payoutSource(escrow, refund)
        val inFlight = inFlight(provider)
        return transition(
            escrow,
            event,
            actor,
            payoutDetails(intentId, provider) + ("reason" to reason),
            payoutKey(escrow, event, intentId),
        ) {
            listOf(Posting.debit(inFlight, amount), Posting.credit(owed, amount))
        }
    }

    /** The account a payout is drawn from, and how much: the seller's net on release, the full deposit on refund. */
    private fun payoutSource(
        escrow: EscrowView,
        refund: Boolean,
    ) = if (refund) refundOwed(escrow.id) to escrow.settlement.deposit else sellerOwed(escrow.id) to escrow.settlement.sellerNet

    private fun inFlight(provider: String) =
        AccountCode("clearing:payouts_in_flight:$provider").also {
            ledger.openAccount(it, AccountType.CLEARING, BalanceStrategy.SNAPSHOT)
        }

    private fun providerAccount(provider: String) =
        AccountCode("asset:provider:$provider").also {
            ledger.openAccount(it, AccountType.ASSET, BalanceStrategy.SNAPSHOT)
        }

    private fun payoutDetails(
        intentId: UUID,
        provider: String,
    ) = mapOf("intentId" to intentId.toString(), "provider" to provider)

    /** A payout can be attempted more than once per escrow, so its postings are keyed by intent, not just by event. */
    private fun payoutKey(
        escrow: EscrowView,
        event: EscrowEvent,
        intentId: UUID,
    ) = "escrow:${escrow.id}:$event:$intentId"

    private fun releasePostings(escrow: EscrowView): List<Posting> {
        val s = escrow.settlement
        val fees = AccountCode(FEE_ACCOUNT)
        ledger.openAccount(fees, AccountType.REVENUE, BalanceStrategy.SNAPSHOT)
        return buildList {
            add(Posting.debit(buyerHeld(escrow.id), s.deposit))
            add(Posting.credit(sellerOwed(escrow.id), s.sellerNet))
            if (s.fee.isPositive) add(Posting.credit(fees, s.fee))
        }
    }

    private fun refundPostings(escrow: EscrowView) =
        listOf(
            Posting.debit(buyerHeld(escrow.id), escrow.settlement.deposit),
            Posting.credit(refundOwed(escrow.id), escrow.settlement.deposit),
        )

    /**
     * Applies [event] to an escrow the caller has already locked with [lock]. Must run inside the caller's transaction.
     */
    private fun transition(
        escrow: EscrowView,
        event: EscrowEvent,
        actor: String,
        details: Map<String, String> = emptyMap(),
        ledgerKey: String = "escrow:${escrow.id}:$event",
        postings: (() -> List<Posting>)? = null,
    ): EscrowView {
        val to = EscrowTransitions.next(escrow.state, event) ?: throw IllegalTransitionException(escrow.id, escrow.state, event)
        postings?.invoke()?.let { lines ->
            ledger.post(JournalRequest(ledgerKey, event.name, lines, escrowId = escrow.id))
        }
        val updated =
            jdbc
                .sql("UPDATE escrows SET state = :to, version = version + 1, updated_at = now() WHERE id = :id AND version = :version")
                .param("to", to.name)
                .param("id", escrow.id)
                .param("version", escrow.version)
                .update()
        check(updated == 1) { "escrow ${escrow.id} changed concurrently despite the row lock" }
        val after = find(escrow.id)
        when (to) {
            EscrowState.AWAITING_DEPOSIT -> scheduleTimer(escrow.id, TimerKind.DEPOSIT_DEADLINE, Instant.now().plus(depositWindow))
            EscrowState.DELIVERED ->
                scheduleTimer(
                    escrow.id,
                    TimerKind.INSPECTION_DEADLINE,
                    Instant.now().plus(Duration.ofHours(escrow.inspectionHours.toLong())),
                )
            else -> Unit
        }
        audit.record(
            ENTITY,
            escrow.id.toString(),
            actor,
            event.name,
            before = mapOf("state" to escrow.state.name, "version" to escrow.version),
            after = mapOf("state" to after.state.name, "version" to after.version) + details,
        )
        outbox(after, "Escrow${event.name.lowercase().split('_').joinToString("") { it.replaceFirstChar(Char::uppercase) }}")
        events.publishEvent(EscrowTransitioned(after, escrow.state, actor))
        return after
    }

    private fun scheduleTimer(
        escrowId: UUID,
        kind: TimerKind,
        fireAt: Instant,
    ) {
        jdbc
            .sql(
                """
                INSERT INTO escrow_timers (id, escrow_id, kind, fire_at) VALUES (:id, :escrow, :kind, :fireAt)
                ON CONFLICT (escrow_id, kind) DO NOTHING
                """.trimIndent(),
            ).param("id", ids.next())
            .param("escrow", escrowId)
            .param("kind", kind.name)
            .param("fireAt", Timestamp.from(fireAt))
            .update()
    }

    /**
     * Locks the escrow for a decision made outside this module (e.g. matching a deposit claim), inside the caller's
     * transaction, so the state it decides on cannot change before it acts.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun lockForDecision(escrowId: UUID): EscrowView = lock(escrowId)

    /** When each of these escrows' timers that have not fired yet will fire: the deposit deadline, the end of inspection. */
    @Transactional(readOnly = true)
    fun deadlines(escrowIds: Collection<UUID>): Map<UUID, Map<TimerKind, Instant>> {
        if (escrowIds.isEmpty()) return emptyMap()
        return jdbc
            .sql("SELECT escrow_id, kind, fire_at FROM escrow_timers WHERE escrow_id IN (:ids) AND fired_at IS NULL")
            .param("ids", escrowIds.toSet())
            .query { rs, _ ->
                Triple(
                    rs.getObject("escrow_id", UUID::class.java),
                    TimerKind.valueOf(rs.getString("kind")),
                    rs.getTimestamp("fire_at").toInstant(),
                )
            }.list()
            .groupBy({ it.first }, { it.second to it.third })
            .mapValues { it.value.toMap() }
    }

    /** When the escrow started waiting for its deposit: receipts older than this cannot be for it. Null if it never did. */
    @Transactional(readOnly = true)
    fun awaitingDepositSince(escrowId: UUID): Instant? =
        jdbc
            .sql("SELECT created_at FROM escrow_timers WHERE escrow_id = :id AND kind = 'DEPOSIT_DEADLINE'")
            .param("id", escrowId)
            .query(Timestamp::class.java)
            .optional()
            .map { it.toInstant() }
            .orElse(null)

    /** Takes the row lock that serialises every change to one escrow. Concurrent callers queue here. */
    internal fun lock(escrowId: UUID): EscrowView {
        jdbc
            .sql("SELECT id FROM escrows WHERE id = :id FOR UPDATE")
            .param("id", escrowId)
            .query(UUID::class.java)
            .optional()
            .orElseThrow { EscrowNotFoundException(escrowId) }
        return find(escrowId)
    }

    private fun requireParty(
        escrow: EscrowView,
        party: Party,
        actor: String,
    ) {
        val expected = if (party == Party.BUYER) escrow.buyerId else escrow.sellerId
        if (actor != expected) throw NotAPartyException(actor, escrow.id, party)
    }

    private fun outbox(
        escrow: EscrowView,
        type: String,
    ) {
        jdbc
            .sql(
                """
                INSERT INTO outbox_events (id, aggregate_type, aggregate_id, event_type, payload)
                VALUES (:id, :aggregate, :aggregateId, :type, CAST(:payload AS jsonb))
                """.trimIndent(),
            ).param("id", ids.next())
            .param("aggregate", ENTITY)
            .param("aggregateId", escrow.id.toString())
            .param("type", type)
            .param("payload", json.writeValueAsString(snapshot(escrow)))
            .update()
    }

    private fun snapshot(view: EscrowView) =
        mapOf(
            "escrowId" to view.id.toString(),
            "state" to view.state.name,
            "version" to view.version,
            "deposit" to view.settlement.deposit.toPlainString(),
        )

    private fun ResultSet.toView(): EscrowView {
        val amount = Money.ofCentimes(getLong("amount"))
        return EscrowView(
            id = getObject("id", UUID::class.java),
            reference = getString("reference"),
            agreementId = getObject("agreement_id", UUID::class.java),
            state = EscrowState.valueOf(getString("state")),
            version = getLong("version"),
            buyerId = getString("buyer_id"),
            sellerId = getString("seller_id"),
            amount = amount,
            feePayer = FeePayer.valueOf(getString("fee_payer")),
            description = getString("description"),
            settlement = Settlement.of(amount, getInt("fee_bps"), FeePayer.valueOf(getString("fee_payer"))),
            payoutDestination = getString("payout_destination"),
            refundDestination = getString("refund_destination"),
            buyerAcceptedAt = getTimestamp("buyer_accepted_at")?.toInstant(),
            sellerAcceptedAt = getTimestamp("seller_accepted_at")?.toInstant(),
            deliveryDeadline = getTimestamp("delivery_deadline").toInstant(),
            inspectionHours = getInt("inspection_hours"),
        )
    }

    companion object {
        const val ENTITY = "escrow"
        const val FEE_ACCOUNT = "revenue:fees:platform"

        /** Keeps `NOT IN (...)` valid when nothing is excluded. */
        private val NO_ESCROW = UUID(0, 0)

        fun buyerHeld(escrowId: UUID) = AccountCode("liability:escrow:$escrowId:buyer")

        fun sellerOwed(escrowId: UUID) = AccountCode("liability:escrow:$escrowId:seller")

        fun refundOwed(escrowId: UUID) = AccountCode("liability:escrow:$escrowId:refund")
    }
}
