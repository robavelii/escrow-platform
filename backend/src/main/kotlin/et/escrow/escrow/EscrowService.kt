package et.escrow.escrow

import et.escrow.audit.AuditTrail
import et.escrow.ledger.AccountCode
import et.escrow.ledger.AccountType
import et.escrow.ledger.BalanceStrategy
import et.escrow.ledger.JournalRequest
import et.escrow.ledger.LedgerService
import et.escrow.ledger.Posting
import et.escrow.shared.Ids
import et.escrow.shared.Money
import org.springframework.beans.factory.annotation.Value
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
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
    @param:Value("\${escrow.deposit-window:PT24H}") private val depositWindow: Duration,
) {
    @Transactional
    fun create(
        terms: NewAgreement,
        createdBy: String,
    ): EscrowView {
        val agreementId = ids.next()
        val escrowId = ids.next()
        jdbc
            .sql(
                """
                INSERT INTO agreements (id, buyer_id, seller_id, amount, fee_bps, fee_payer, description, delivery_deadline,
                                        inspection_hours, terms_version, payout_destination, created_by)
                VALUES (:id, :buyer, :seller, :amount, :fee, :payer, :description, :deadline, :inspection, :terms,
                        :destination, :createdBy)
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
                SELECT e.id, e.agreement_id, e.state, e.version, a.buyer_id, a.seller_id, a.amount, a.fee_bps, a.fee_payer,
                       a.payout_destination, a.buyer_accepted_at, a.seller_accepted_at, a.delivery_deadline, a.inspection_hours
                FROM escrows e JOIN agreements a ON a.id = e.agreement_id
                WHERE e.id = :id
                """.trimIndent(),
            ).param("id", escrowId)
            .query { rs, _ -> rs.toView() }
            .optional()
            .orElseThrow { EscrowNotFoundException(escrowId) }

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
        val providerAccount = AccountCode("asset:provider:$provider")
        ledger.openAccount(providerAccount, AccountType.ASSET, BalanceStrategy.SNAPSHOT)
        return transition(escrow, EscrowEvent.DEPOSIT_CONFIRMED, actor, mapOf("provider" to provider, "reference" to providerReference)) {
            listOf(Posting.debit(providerAccount, amount), Posting.credit(buyerHeld(escrowId), amount))
        }
    }

    @Transactional
    fun flagDepositMismatch(
        escrowId: UUID,
        actor: String,
        reason: String,
    ) = transition(lock(escrowId), EscrowEvent.DEPOSIT_MISMATCH, actor, mapOf("reason" to reason))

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
        postings: (() -> List<Posting>)? = null,
    ): EscrowView {
        val to = EscrowTransitions.next(escrow.state, event) ?: throw IllegalTransitionException(escrow.id, escrow.state, event)
        postings?.invoke()?.let { lines ->
            ledger.post(JournalRequest("escrow:${escrow.id}:$event", event.name, lines, escrowId = escrow.id))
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
            agreementId = getObject("agreement_id", UUID::class.java),
            state = EscrowState.valueOf(getString("state")),
            version = getLong("version"),
            buyerId = getString("buyer_id"),
            sellerId = getString("seller_id"),
            settlement = Settlement.of(amount, getInt("fee_bps"), FeePayer.valueOf(getString("fee_payer"))),
            payoutDestination = getString("payout_destination"),
            buyerAcceptedAt = getTimestamp("buyer_accepted_at")?.toInstant(),
            sellerAcceptedAt = getTimestamp("seller_accepted_at")?.toInstant(),
            deliveryDeadline = getTimestamp("delivery_deadline").toInstant(),
            inspectionHours = getInt("inspection_hours"),
        )
    }

    companion object {
        const val ENTITY = "escrow"
        const val FEE_ACCOUNT = "revenue:fees:platform"

        fun buyerHeld(escrowId: UUID) = AccountCode("liability:escrow:$escrowId:buyer")

        fun sellerOwed(escrowId: UUID) = AccountCode("liability:escrow:$escrowId:seller")

        fun refundOwed(escrowId: UUID) = AccountCode("liability:escrow:$escrowId:refund")
    }
}
