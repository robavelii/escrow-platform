package et.escrow.payments

import et.escrow.audit.AuditTrail
import et.escrow.ledger.AccountCode
import et.escrow.ledger.AccountType
import et.escrow.ledger.BalanceStrategy
import et.escrow.ledger.JournalRequest
import et.escrow.ledger.LedgerService
import et.escrow.ledger.Posting
import et.escrow.ops.AlertSeverity
import et.escrow.ops.Alerts
import et.escrow.ops.Approval
import et.escrow.ops.ApprovalHandler
import et.escrow.ops.Limit
import et.escrow.ops.Limits
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

/**
 * Returning unallocated money to its payer (roadmap 4.4): money that reached a wallet and funds no escrow (the wrong
 * amount, a deal that was cancelled) is paid back whole, as a RETURN payout of the receipt.
 *
 * The receipt is marked RETURN and its PENDING intent created together, when a second operator approves; the payout
 * worker submits it like any payout, and [PayoutSettlement] settles it here instead of on an escrow:
 *
 * - submitted: the money moves from the wallet's unallocated receipts to in flight;
 * - succeeded: it leaves the wallet's cash;
 * - failed (refused by the provider, or an UNKNOWN return found not executed): it is unallocated again, back in the
 *   queue for operators to decide on, never retried by itself;
 * - UNKNOWN: it stays in flight until operators settle it, as any UNKNOWN payout.
 *
 * Only the provider that pays from the receipt's own wallet (`telebirr:<wallet>`, the payment phone) may return it, so
 * the money leaves the wallet it came into.
 */
@Service
class ReceiptReturns(
    private val jdbc: JdbcClient,
    private val receipts: TelebirrReceipts,
    private val intents: PaymentIntents,
    private val providers: PaymentProviders,
    private val ledger: LedgerService,
    private val limits: Limits,
    private val alerts: Alerts,
    private val audit: AuditTrail,
) {
    /** Why [transactionId] cannot be returned to [destination], or null when it can. Locks nothing. */
    @Transactional(readOnly = true)
    fun problem(
        transactionId: String,
        destination: PayoutDestination,
    ): String? {
        val receipt = receipts.find(transactionId) ?: return "no receipt is recorded for this transaction"
        return problem(receipt, destination)
    }

    /** Marks the receipt RETURN and creates its PENDING return payout, for the worker to submit. */
    @Transactional
    fun request(
        transactionId: String,
        destination: PayoutDestination,
        actor: String,
    ): PaymentIntent {
        val receipt = receipts.lock(transactionId) ?: throw IllegalStateException("no receipt is recorded for this transaction")
        problem(receipt, destination)?.let { throw IllegalStateException(it) }
        check(setAllocation(transactionId, from = ReceiptAllocation.UNALLOCATED, to = ReceiptAllocation.RETURN)) {
            "the receipt is no longer unallocated"
        }
        val intent =
            intents.createPayout(
                NewPayout(null, PayoutKind.RETURN, receipt.amount, provider(receipt.wallet), destination, transactionId),
                actor,
            )
        audit.record(ENTITY, transactionId, actor, "RETURN_REQUESTED", after = mapOf("intentId" to intent.id.toString()))
        return intent
    }

    /** The worker handed the return to its provider: the money is in flight. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun submitted(intent: PaymentIntent) {
        val receipt = lockFor(intent)
        post(
            intent,
            "SUBMITTED",
            Posting.debit(receipts.unallocated(receipt.wallet), intent.amount),
            Posting.credit(inFlight(intent), intent.amount),
        )
    }

    /** The provider paid it: the money has left the wallet. The receipt stays RETURN for good. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun confirmed(
        intent: PaymentIntent,
        actor: String,
    ) {
        val receipt = lockFor(intent)
        post(
            intent,
            "RETURNED",
            Posting.debit(inFlight(intent), intent.amount),
            Posting.credit(receipts.cash(receipt.wallet), intent.amount),
        )
        audit.record(ENTITY, receipt.transactionId, actor, "RETURNED", after = mapOf("intentId" to intent.id.toString()))
    }

    /** It was not paid: the money is unallocated again, and operators are told. Call after the intent is FAILED. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun failed(
        intent: PaymentIntent,
        actor: String,
        reason: String,
    ) {
        val receipt = lockFor(intent)
        post(
            intent,
            "FAILED",
            Posting.debit(inFlight(intent), intent.amount),
            Posting.credit(receipts.unallocated(receipt.wallet), intent.amount),
        )
        check(setAllocation(receipt.transactionId, from = ReceiptAllocation.RETURN, to = ReceiptAllocation.UNALLOCATED)) {
            "receipt ${receipt.transactionId} is not being returned"
        }
        audit.record(
            ENTITY,
            receipt.transactionId,
            actor,
            "RETURN_FAILED",
            after =
                mapOf(
                    "intentId" to intent.id.toString(),
                    "reason" to reason,
                ),
        )
        alerts.raise(
            KIND_RETURN_FAILED,
            receipt.transactionId,
            AlertSeverity.WARNING,
            "returning ${intent.amount.toPlainString()} ETB (${receipt.transactionId}) failed: $reason. It is unallocated again.",
            mapOf("intentId" to intent.id.toString()),
            actor,
        )
    }

    private fun problem(
        receipt: RecordedReceipt,
        destination: PayoutDestination,
    ): String? {
        val provider = providers.find(provider(receipt.wallet))
        return when {
            receipt.allocation != ReceiptAllocation.UNALLOCATED -> "the receipt is not unallocated (${receipt.allocation})"
            provider == null -> "no payout provider pays from wallet ${receipt.wallet}"
            !provider.capabilities.canPayOut(destination, receipt.amount) -> "wallet ${receipt.wallet} cannot pay this destination"
            receipt.amount > limits.get(Limit.ESCROW_AMOUNT_MAX) -> "the receipt is above the per-payout limit"
            else -> null
        }
    }

    private fun lockFor(intent: PaymentIntent): RecordedReceipt {
        check(intent.kind == PayoutKind.RETURN) { "payment intent ${intent.id} is not a return" }
        return receipts.lock(intent.receiptTransactionId!!) ?: error("receipt ${intent.receiptTransactionId} vanished")
    }

    private fun setAllocation(
        transactionId: String,
        from: ReceiptAllocation,
        to: ReceiptAllocation,
    ) = jdbc
        .sql("UPDATE telebirr_receipts SET allocation = :to WHERE transaction_id = :txn AND allocation = :from")
        .param("to", to.name)
        .param("from", from.name)
        .param("txn", transactionId)
        .update() == 1

    private fun post(
        intent: PaymentIntent,
        step: String,
        vararg postings: Posting,
    ) {
        ledger.post(
            JournalRequest(
                "receipt:${intent.receiptTransactionId}:RETURN_$step:${intent.id}",
                "RECEIPT_RETURN_$step",
                postings.toList(),
                description = "return of an unallocated receipt",
            ),
        )
    }

    private fun inFlight(intent: PaymentIntent) =
        AccountCode("clearing:payouts_in_flight:${intent.provider}").also {
            ledger.openAccount(it, AccountType.CLEARING, BalanceStrategy.SNAPSHOT)
        }

    private fun provider(wallet: String) = "telebirr:$wallet"

    companion object {
        const val ENTITY = "telebirr_receipt"
        const val KIND_RETURN_FAILED = "RECEIPT_RETURN_FAILED"
    }
}

/**
 * RETURN_RECEIPT {transactionId, destination, evidence}: two operators send an unallocated receipt back, whole, to the
 * Telebirr number that paid it. The number is typed by the maker and checked by the checker against the evidence (the
 * wallet's history, the payer's own account of the transfer): the credit SMS no longer shows the sender's full number.
 */
@Component
class ReturnReceiptHandler(
    private val returns: ReceiptReturns,
) : ApprovalHandler {
    override val action = "RETURN_RECEIPT"

    override fun validate(payload: Map<String, Any?>) {
        val (transactionId, destination) = target(payload)
        returns.problem(transactionId, destination)?.let { throw IllegalArgumentException(it) }
    }

    override fun execute(approval: Approval) {
        val (transactionId, destination) = target(approval.payload)
        returns.request(transactionId, destination, approval.decidedBy!!)
    }

    private fun target(payload: Map<String, Any?>): Pair<String, PayoutDestination> {
        val transactionId =
            (payload["transactionId"] as? String)?.takeIf { REFERENCE.matches(it) }
                ?: throw IllegalArgumentException("RETURN_RECEIPT needs the Telebirr 'transactionId'")
        val number =
            (payload["destination"] as? String)?.takeIf { NUMBER.matches(it) }
                ?: throw IllegalArgumentException("RETURN_RECEIPT needs the payer's Telebirr number as 'destination' (09… or 2519…)")
        require((payload["evidence"] as? String)?.isNotBlank() == true) {
            "RETURN_RECEIPT needs the 'evidence' that this number paid the receipt"
        }
        return transactionId to PayoutDestination("telebirr:$number")
    }

    private companion object {
        val REFERENCE = Regex("^[A-Z0-9]{6,40}$")
        val NUMBER = Regex("^(09\\d{8}|2519\\d{8})$")
    }
}
