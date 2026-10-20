package et.escrow.payments

import et.escrow.escrow.EscrowService
import et.escrow.escrow.EscrowState
import et.escrow.ledger.JournalRequest
import et.escrow.ledger.LedgerService
import et.escrow.ledger.Posting
import et.escrow.ops.Approval
import et.escrow.ops.ApprovalHandler
import et.escrow.shared.Money
import org.springframework.beans.factory.annotation.Value
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * An operator's decision on money that arrived but funded nothing: an unallocated Telebirr receipt is allocated to the
 * escrow it was meant for. The receipt must be exactly the deposit, or the unique device amount that escrow was given
 * (a few centimes short, which the platform absorbs as on the device path).
 */
@Service
class ReceiptAllocations(
    private val jdbc: JdbcClient,
    private val escrows: EscrowService,
    private val receipts: TelebirrReceipts,
) {
    /** Why [transactionId] cannot fund [escrowId], or null when it can. Locks nothing. */
    @Transactional(readOnly = true)
    fun problem(
        transactionId: String,
        escrowId: UUID,
    ): String? {
        val receipt =
            jdbc
                .sql("SELECT wallet, amount, allocation FROM telebirr_receipts WHERE transaction_id = :txn")
                .param("txn", transactionId)
                .query { rs, _ -> Triple(rs.getString("wallet"), Money.ofCentimes(rs.getLong("amount")), rs.getString("allocation")) }
                .optional()
                .orElse(null) ?: return "no receipt is recorded for this transaction"
        val escrow = runCatching { escrows.find(escrowId) }.getOrNull() ?: return "escrow $escrowId not found"
        return problem(
            receipt.first,
            receipt.second,
            receipt.third == ReceiptAllocation.UNALLOCATED.name,
            escrowId,
            escrow.state,
            escrow.settlement.deposit,
        )
    }

    /** Why a new receipt of [amount] at [wallet] could not fund [escrowId], or null when it could. Locks nothing. */
    @Transactional(readOnly = true)
    fun problem(
        wallet: String,
        amount: Money,
        escrowId: UUID,
    ): String? {
        val escrow = runCatching { escrows.find(escrowId) }.getOrNull() ?: return "escrow $escrowId not found"
        return problem(wallet, amount, true, escrowId, escrow.state, escrow.settlement.deposit)
    }

    @Transactional
    fun allocate(
        transactionId: String,
        escrowId: UUID,
        actor: String,
    ) {
        // The escrow before the receipt, as both deposit paths lock them.
        val escrow = escrows.lockForDecision(escrowId)
        val receipt = receipts.lock(transactionId) ?: throw IllegalStateException("no receipt is recorded for this transaction")
        val deposit = escrow.settlement.deposit
        problem(receipt.wallet, receipt.amount, receipt.allocation == ReceiptAllocation.UNALLOCATED, escrowId, escrow.state, deposit)
            ?.let { throw IllegalStateException(it) }
        check(receipts.allocate(transactionId, escrowId)) { "the receipt is no longer unallocated" }
        val sources =
            buildList {
                add(Posting.debit(receipts.unallocated(receipt.wallet), receipt.amount))
                if (receipt.amount != deposit) add(Posting.debit(receipts.matchingCost(receipt.wallet), deposit - receipt.amount))
            }
        escrows.fundDeposit(escrowId, sources, "telebirr:${receipt.wallet}", transactionId, actor)
    }

    private fun problem(
        wallet: String,
        amount: Money,
        unallocated: Boolean,
        escrowId: UUID,
        state: EscrowState,
        deposit: Money,
    ): String? =
        when {
            !unallocated -> "the receipt is already allocated"
            state !in WAITING -> "the escrow is $state, not waiting for a deposit"
            amount == deposit -> null
            !uniqueAmountOf(escrowId, wallet, amount) ->
                "the receipt is ${amount.toPlainString()} ETB; the escrow needs ${deposit.toPlainString()} ETB"
            else -> null
        }

    private companion object {
        val WAITING = setOf(EscrowState.AWAITING_DEPOSIT, EscrowState.DEPOSIT_REVIEW)
    }

    /** Whether [amount] is the unique device amount [escrowId] was given at [wallet], now or before. */
    private fun uniqueAmountOf(
        escrowId: UUID,
        wallet: String,
        amount: Money,
    ) = jdbc
        .sql("SELECT count(*) FROM device_deposit_amounts WHERE escrow_id = :escrow AND wallet = :wallet AND amount = :amount")
        .param("escrow", escrowId)
        .param("wallet", wallet)
        .param("amount", amount.centimes)
        .query(Long::class.java)
        .single() > 0
}

/** ALLOCATE_RECEIPT {transactionId, escrowId}: two operators attribute an unallocated receipt to an escrow, funding it. */
@Component
class AllocateReceiptHandler(
    private val allocations: ReceiptAllocations,
) : ApprovalHandler {
    override val action = "ALLOCATE_RECEIPT"

    override fun validate(payload: Map<String, Any?>) {
        val (transactionId, escrowId) = target(payload)
        allocations.problem(transactionId, escrowId)?.let { throw IllegalArgumentException(it) }
    }

    override fun execute(approval: Approval) {
        val (transactionId, escrowId) = target(approval.payload)
        allocations.allocate(transactionId, escrowId, approval.decidedBy!!)
    }

    private fun target(payload: Map<String, Any?>): Pair<String, UUID> {
        val transactionId =
            (payload["transactionId"] as? String)?.takeIf { REFERENCE.matches(it) }
                ?: throw IllegalArgumentException("ALLOCATE_RECEIPT needs the Telebirr 'transactionId'")
        val escrowId =
            (payload["escrowId"] as? String)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                ?: throw IllegalArgumentException("ALLOCATE_RECEIPT needs an 'escrowId'")
        return transactionId to escrowId
    }

    private companion object {
        val REFERENCE = Regex("^[A-Z0-9]{6,40}$")
    }
}

/**
 * Money an operator records from evidence (roadmap 4.4): a credit no balance delta confirmed (`DEPOSIT_UNCORROBORATED`)
 * but that the wallet's history shows, or a deposit claim in review whose money the device never recorded. Recorded as
 * an unallocated receipt, like the device records money that fits no escrow, and allocated to [escrowId] at once when
 * one is given. Wallet reconciliation is the check on it: a receipt recorded for money that is not in the wallet shows
 * as a shortfall and pauses payouts.
 */
@Service
class OperatorReceipts(
    private val receipts: TelebirrReceipts,
    private val allocations: ReceiptAllocations,
    private val escrows: EscrowService,
    private val ledger: LedgerService,
    @param:Value("\${payments.telebirr.wallet-id:}") private val walletId: String,
) {
    /** Why the receipt cannot be recorded (or cannot fund [escrowId]), or null when it can. Locks nothing. */
    @Transactional(readOnly = true)
    fun problem(
        transactionId: String,
        amount: Money,
        escrowId: UUID?,
    ): String? =
        when {
            walletId.isBlank() -> "no receiving wallet is configured"
            !amount.isPositive -> "the amount must be positive"
            receipts.exists(transactionId) -> "the transaction is already recorded"
            escrowId != null -> allocations.problem(walletId, amount, escrowId)
            else -> null
        }

    @Transactional
    fun record(
        transactionId: String,
        amount: Money,
        escrowId: UUID?,
        actor: String,
    ) {
        // The escrow before the receipt, as both deposit paths lock them.
        escrowId?.let { escrows.lockForDecision(it) }
        problem(transactionId, amount, escrowId)?.let { throw IllegalStateException(it) }
        check(receipts.claim(transactionId, walletId, amount, ReceiptSource.OPERATOR, null)) { "the transaction is already recorded" }
        ledger.post(
            JournalRequest(
                "telebirr:receipt:$transactionId",
                "UNALLOCATED_RECEIPT",
                listOf(Posting.debit(receipts.cash(walletId), amount), Posting.credit(receipts.unallocated(walletId), amount)),
                description = "receipt recorded by operators from evidence",
            ),
        )
        escrowId?.let { allocations.allocate(transactionId, it, actor) }
    }
}

/**
 * RECORD_RECEIPT {transactionId, amount, evidence, escrowId?}: two operators record money the wallet received that the
 * ledger does not have, from evidence (the wallet's history, a Verify.ET lookup); with an escrowId it funds that escrow.
 */
@Component
class RecordReceiptHandler(
    private val operatorReceipts: OperatorReceipts,
) : ApprovalHandler {
    override val action = "RECORD_RECEIPT"

    override fun validate(payload: Map<String, Any?>) {
        val target = target(payload)
        operatorReceipts.problem(target.transactionId, target.amount, target.escrowId)?.let { throw IllegalArgumentException(it) }
    }

    override fun execute(approval: Approval) {
        val target = target(approval.payload)
        operatorReceipts.record(target.transactionId, target.amount, target.escrowId, approval.decidedBy!!)
    }

    private data class Target(
        val transactionId: String,
        val amount: Money,
        val escrowId: UUID?,
    )

    private fun target(payload: Map<String, Any?>): Target {
        val transactionId =
            (payload["transactionId"] as? String)?.takeIf { REFERENCE.matches(it) }
                ?: throw IllegalArgumentException("RECORD_RECEIPT needs the Telebirr 'transactionId'")
        val amount =
            (payload["amount"] as? String)?.let { runCatching { Money.parse(it) }.getOrNull() }
                ?: throw IllegalArgumentException("RECORD_RECEIPT needs the 'amount' in ETB, e.g. \"750.00\"")
        require((payload["evidence"] as? String)?.isNotBlank() == true) {
            "RECORD_RECEIPT needs the 'evidence' that the money arrived (the wallet's history, a Verify.ET lookup)"
        }
        val escrowId =
            payload["escrowId"]?.let { id ->
                (id as? String)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                    ?: throw IllegalArgumentException("'escrowId' must be an escrow id")
            }
        return Target(transactionId, amount, escrowId)
    }

    private companion object {
        val REFERENCE = Regex("^[A-Z0-9]{6,40}$")
    }
}
