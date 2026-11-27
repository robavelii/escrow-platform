package et.escrow.escrow

import et.escrow.shared.Money
import java.time.Instant
import java.util.UUID

enum class EscrowState(
    val terminal: Boolean = false,
) {
    DRAFT,
    AWAITING_DEPOSIT,
    DEPOSIT_REVIEW,
    FUNDED,
    DELIVERED,
    DISPUTED,
    RELEASE_PENDING,
    PAYOUT_IN_FLIGHT,
    PAYOUT_UNKNOWN,
    RELEASED(terminal = true),
    REFUND_PENDING,
    REFUND_IN_FLIGHT,
    REFUND_UNKNOWN,
    REFUNDED(terminal = true),
    CANCELLED(terminal = true),
    EXPIRED(terminal = true),
}

enum class EscrowEvent {
    BOTH_ACCEPTED,
    CANCELLED,
    DEPOSIT_DEADLINE_PASSED,
    DEPOSIT_CONFIRMED,
    DEPOSIT_MISMATCH,
    DEPOSIT_REJECTED,
    DELIVERED,
    RECEIPT_CONFIRMED,
    INSPECTION_ELAPSED,
    DISPUTE_OPENED,
    RESOLVED_RELEASE,
    RESOLVED_REFUND,
    REFUND_AGREED,
    PAYOUT_SUBMITTED,
    PAYOUT_CONFIRMED,
    PAYOUT_OUTCOME_UNKNOWN,
    PAYOUT_FAILED,
    REFUND_SUBMITTED,
    REFUND_CONFIRMED,
    REFUND_OUTCOME_UNKNOWN,
    REFUND_FAILED,
}

/**
 * The escrow state machine. The database holds the same table (`escrow_transitions`) and rejects any state change
 * not in it; a test asserts the two are identical.
 */
object EscrowTransitions {
    private val table: Map<Pair<EscrowEvent, EscrowState>, EscrowState> =
        buildMap {
            fun on(
                event: EscrowEvent,
                vararg from: EscrowState,
                to: EscrowState,
            ) = from.forEach { put(event to it, to) }
            on(EscrowEvent.BOTH_ACCEPTED, EscrowState.DRAFT, to = EscrowState.AWAITING_DEPOSIT)
            on(EscrowEvent.CANCELLED, EscrowState.DRAFT, EscrowState.AWAITING_DEPOSIT, to = EscrowState.CANCELLED)
            on(EscrowEvent.DEPOSIT_DEADLINE_PASSED, EscrowState.AWAITING_DEPOSIT, to = EscrowState.EXPIRED)
            on(EscrowEvent.DEPOSIT_CONFIRMED, EscrowState.AWAITING_DEPOSIT, EscrowState.DEPOSIT_REVIEW, to = EscrowState.FUNDED)
            on(EscrowEvent.DEPOSIT_MISMATCH, EscrowState.AWAITING_DEPOSIT, to = EscrowState.DEPOSIT_REVIEW)
            on(EscrowEvent.DEPOSIT_REJECTED, EscrowState.DEPOSIT_REVIEW, to = EscrowState.CANCELLED)
            on(EscrowEvent.DELIVERED, EscrowState.FUNDED, to = EscrowState.DELIVERED)
            on(EscrowEvent.RECEIPT_CONFIRMED, EscrowState.FUNDED, EscrowState.DELIVERED, to = EscrowState.RELEASE_PENDING)
            on(EscrowEvent.INSPECTION_ELAPSED, EscrowState.DELIVERED, to = EscrowState.RELEASE_PENDING)
            on(EscrowEvent.DISPUTE_OPENED, EscrowState.FUNDED, EscrowState.DELIVERED, to = EscrowState.DISPUTED)
            on(EscrowEvent.RESOLVED_RELEASE, EscrowState.DISPUTED, to = EscrowState.RELEASE_PENDING)
            on(EscrowEvent.RESOLVED_REFUND, EscrowState.DISPUTED, to = EscrowState.REFUND_PENDING)
            on(EscrowEvent.REFUND_AGREED, EscrowState.FUNDED, to = EscrowState.REFUND_PENDING)
            on(EscrowEvent.PAYOUT_SUBMITTED, EscrowState.RELEASE_PENDING, to = EscrowState.PAYOUT_IN_FLIGHT)
            on(EscrowEvent.PAYOUT_CONFIRMED, EscrowState.PAYOUT_IN_FLIGHT, EscrowState.PAYOUT_UNKNOWN, to = EscrowState.RELEASED)
            on(EscrowEvent.PAYOUT_OUTCOME_UNKNOWN, EscrowState.PAYOUT_IN_FLIGHT, to = EscrowState.PAYOUT_UNKNOWN)
            on(EscrowEvent.PAYOUT_FAILED, EscrowState.PAYOUT_IN_FLIGHT, EscrowState.PAYOUT_UNKNOWN, to = EscrowState.RELEASE_PENDING)
            on(EscrowEvent.REFUND_SUBMITTED, EscrowState.REFUND_PENDING, to = EscrowState.REFUND_IN_FLIGHT)
            on(EscrowEvent.REFUND_CONFIRMED, EscrowState.REFUND_IN_FLIGHT, EscrowState.REFUND_UNKNOWN, to = EscrowState.REFUNDED)
            on(EscrowEvent.REFUND_OUTCOME_UNKNOWN, EscrowState.REFUND_IN_FLIGHT, to = EscrowState.REFUND_UNKNOWN)
            on(EscrowEvent.REFUND_FAILED, EscrowState.REFUND_IN_FLIGHT, EscrowState.REFUND_UNKNOWN, to = EscrowState.REFUND_PENDING)
        }

    fun next(
        from: EscrowState,
        event: EscrowEvent,
    ): EscrowState? = table[event to from]

    /** Every allowed transition as (event, from, to), for comparison with the database. */
    fun all(): Set<Triple<EscrowEvent, EscrowState, EscrowState>> = table.map { (k, v) -> Triple(k.first, k.second, v) }.toSet()
}

enum class FeePayer { BUYER, SELLER }

enum class Party { BUYER, SELLER }

data class NewAgreement(
    val buyerId: String,
    val sellerId: String,
    val amount: Money,
    val feeBasisPoints: Int,
    val feePayer: FeePayer,
    val description: String,
    val deliveryDeadline: Instant,
    val inspectionHours: Int,
    val termsVersion: String,
    val payoutDestination: String,
    /** Where a refund goes. Without one, a refund waits for an operator instead of being paid out automatically. */
    val refundDestination: String? = null,
) {
    init {
        require(buyerId != sellerId) { "buyer and seller must differ" }
        require(amount.isPositive) { "amount must be positive" }
        require(feeBasisPoints in 0..10_000) { "fee basis points must be in 0..10000" }
        require(inspectionHours in 1..720) { "inspection window must be 1..720 hours" }
        require(description.isNotBlank()) { "description is required" }
        require(payoutDestination.isNotBlank()) { "payout destination is required" }
        require(refundDestination == null || refundDestination.isNotBlank()) { "refund destination must not be blank" }
    }
}

/** Money movements implied by an agreement's terms. */
data class Settlement(
    /** What the buyer must deposit. */
    val deposit: Money,
    /** What the seller receives on release. */
    val sellerNet: Money,
    /** Platform fee, taken on release. Nothing is charged on a refund. */
    val fee: Money,
) {
    companion object {
        fun of(
            amount: Money,
            feeBasisPoints: Int,
            feePayer: FeePayer,
        ): Settlement {
            val fee = amount.basisPoints(feeBasisPoints)
            return when (feePayer) {
                FeePayer.BUYER -> Settlement(deposit = amount + fee, sellerNet = amount, fee = fee)
                FeePayer.SELLER -> Settlement(deposit = amount, sellerNet = amount - fee, fee = fee)
            }
        }
    }
}

/** Published inside the transaction that moved an escrow; listeners that act after commit see only committed moves. */
data class EscrowTransitioned(
    val escrow: EscrowView,
    val from: EscrowState,
    /** Who caused it, as the audit trail records them. */
    val actor: String,
)

/** One recorded event in an escrow's life. */
data class EscrowHistoryEntry(
    val event: String,
    /** The state the escrow was in after the event. */
    val state: String,
    val actor: String,
    val at: java.time.Instant,
)

data class EscrowView(
    val id: UUID,
    /** `ESC-XXXX-XXXX`: what people quote and search by (V25). */
    val reference: String,
    val agreementId: UUID,
    val state: EscrowState,
    val version: Long,
    val buyerId: String,
    val sellerId: String,
    /** The price agreed, before any fee. */
    val amount: Money,
    val feePayer: FeePayer,
    val description: String,
    val settlement: Settlement,
    val payoutDestination: String,
    val refundDestination: String?,
    val buyerAcceptedAt: Instant?,
    val sellerAcceptedAt: Instant?,
    val deliveryDeadline: Instant,
    val inspectionHours: Int,
)

open class EscrowException(
    message: String,
) : RuntimeException(message)

class EscrowNotFoundException(
    id: UUID,
) : EscrowException("escrow $id not found")

class IllegalTransitionException(
    val escrowId: UUID,
    val from: EscrowState,
    val event: EscrowEvent,
) : EscrowException("escrow $escrowId cannot handle $event in state $from")

class NotAPartyException(
    actor: String,
    escrowId: UUID,
    required: Party,
) : EscrowException("$actor is not the ${required.name.lowercase()} of escrow $escrowId")

class DepositAmountMismatchException(
    expected: Money,
    received: Money,
) : EscrowException("deposit of $received does not match the required $expected")
