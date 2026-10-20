package et.escrow.payments

import et.escrow.shared.Money
import java.time.Instant
import java.util.UUID

/** Where a payout goes, such as `telebirr:09…` or `bank:cbe:1000…`. The scheme picks which providers can pay it. */
@JvmInline
value class PayoutDestination(
    val value: String,
) {
    init {
        require(PATTERN.matches(value)) { "invalid payout destination" }
    }

    val scheme: String get() = value.substringBefore(':')

    /** Redacted: destinations hold phone and account numbers, which must never reach logs. */
    override fun toString() = "$scheme:***"

    private companion object {
        val PATTERN = Regex("^[a-z][a-z0-9_]*:\\S{1,180}$")
    }
}

/** RELEASE and REFUND pay out an escrow; RETURN sends an unallocated receipt back to its payer. */
enum class PayoutKind { RELEASE, REFUND, RETURN }

enum class IntentStatus(
    val terminal: Boolean = false,
) {
    /** Created, not yet handed to the provider. */
    PENDING,

    /** Handed to the provider. Committed before the call, so a crash mid-call never leads to a second submission. */
    SUBMITTED,

    /** The call timed out or errored, so nobody knows whether money moved. Resolved by lookup, never by resubmitting. */
    UNKNOWN,
    SUCCEEDED(terminal = true),

    /** Not executed, guaranteed by the provider or because it was never sent. A new intent may be created. */
    FAILED(terminal = true),
}

/**
 * The payment intent state machine. The database holds the same table (`payment_intent_transitions`) and rejects any
 * status change not in it; a test asserts the two are identical.
 */
object IntentTransitions {
    private val table: Set<Pair<IntentStatus, IntentStatus>> =
        setOf(
            IntentStatus.PENDING to IntentStatus.SUBMITTED,
            IntentStatus.PENDING to IntentStatus.FAILED,
            IntentStatus.SUBMITTED to IntentStatus.SUCCEEDED,
            IntentStatus.SUBMITTED to IntentStatus.FAILED,
            IntentStatus.SUBMITTED to IntentStatus.UNKNOWN,
            IntentStatus.UNKNOWN to IntentStatus.SUCCEEDED,
            IntentStatus.UNKNOWN to IntentStatus.FAILED,
        )

    fun allowed(
        from: IntentStatus,
        to: IntentStatus,
    ) = (from to to) in table

    fun all(): Set<Pair<IntentStatus, IntentStatus>> = table
}

data class NewPayout(
    val escrowId: UUID?,
    val kind: PayoutKind,
    val amount: Money,
    val provider: String,
    val destination: PayoutDestination,
    /** The receipt a RETURN sends back; null for an escrow's payout. */
    val receiptTransactionId: String? = null,
) {
    init {
        require(amount.isPositive) { "payout amount must be positive" }
        require((kind == PayoutKind.RETURN) == (escrowId == null && receiptTransactionId != null)) {
            "a RETURN pays out a receipt, any other payout an escrow"
        }
        require(escrowId == null || receiptTransactionId == null) { "a payout is for an escrow or a receipt, not both" }
    }
}

data class PaymentIntent(
    val id: UUID,
    /** The escrow paid out; null for a RETURN. */
    val escrowId: UUID?,
    val kind: PayoutKind,
    val amount: Money,
    val provider: String,
    val destination: PayoutDestination,
    val status: IntentStatus,
    val providerReference: String?,
    val version: Long,
    val createdAt: Instant,
    val submittedAt: Instant?,
    val completedAt: Instant?,
    /** The receipt a RETURN sends back; null for an escrow's payout. */
    val receiptTransactionId: String? = null,
) {
    fun toRequest() = PayoutRequest(id, amount, destination)
}

/**
 * Published when a payout's outcome changes: it SUCCEEDED, FAILED, or became UNKNOWN. Wallet reconciliation listens, so
 * the wallet is checked after every payout.
 */
data class PayoutSettled(
    val intentId: UUID,
    val provider: String,
    val status: IntentStatus,
)

open class PaymentException(
    message: String,
) : RuntimeException(message)

class PaymentIntentNotFoundException(
    id: UUID,
) : PaymentException("payment intent $id not found")

class IllegalIntentTransitionException(
    val intentId: UUID,
    val from: IntentStatus,
    val to: IntentStatus,
) : PaymentException("payment intent $intentId cannot move from $from to $to")

class PayoutConflictException(
    owner: Any,
    kind: PayoutKind,
) : PaymentException("$owner already has a live ${kind.name.lowercase()} payout with different terms")

class ProviderReferenceConflictException(
    intentId: UUID,
) : PaymentException("provider reported a different reference for payment intent $intentId than the one recorded")

class UnknownProviderException(
    name: String,
) : PaymentException("no payment provider named '$name'")

class ProviderCannotPayException(
    provider: String,
    destination: PayoutDestination,
    amount: Money,
) : PaymentException("$provider cannot pay $amount to a ${destination.scheme} destination")

/** Thrown by an adapter when the outcome of a call is unknown. Callers must treat the payout as UNKNOWN. */
open class ProviderException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

class ProviderTimeoutException(
    provider: String,
    reference: String,
) : ProviderException("$provider did not answer in time for payout $reference")
