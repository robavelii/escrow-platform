package et.escrow.payments

import et.escrow.shared.Money
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** A request to verify that a transfer with [reference] happened on [provider] (e.g. `telebirr`). */
data class VerificationRequest(
    /** Our claim's ID. Sent as the verifier's idempotency key, so a retry never pays for a second verification. */
    val claimId: UUID,
    val provider: String,
    val reference: String,
) {
    init {
        require(REFERENCE.matches(reference)) { "a transaction reference is 6..40 upper-case letters and digits" }
    }

    private companion object {
        val REFERENCE = Regex("^[A-Z0-9]{6,40}$")
    }
}

data class SettlementMatch(
    val matched: Boolean,
    val ambiguous: Boolean,
)

/**
 * The provider's own receipt for a transfer, normalised. It is evidence, never an instruction: callers re-check every
 * field against their own records before money moves.
 */
data class ReferenceEvidence(
    val provider: String,
    val reference: String,
    val amount: Money,
    /** As the provider shows it; may be masked, e.g. `2519****0000`. */
    val receiverAccount: String?,
    val receiverName: String?,
    val senderName: String?,
    val transactionTime: Instant,
    /** Whether this was the first time anyone confirmed the receipt; null when the verifier did not say. */
    val firstConfirmation: Boolean?,
    /** Whether the receiver matched one of our registered accounts; null when the verifier did not say. */
    val settlementMatch: SettlementMatch?,
    /** The receipt fields as received, for the record. Holds personal data: store it, never log it. */
    val rawRedacted: String,
)

enum class Severity {
    /** Retry later; nothing is wrong on our side (rate limit, outage, timeout, kill switch). */
    TRANSIENT,

    /** Needs attention but not urgently (e.g. verification credits used up). */
    OPS_ALERT,

    /** Something is broken (key revoked, scope missing, a bug such as an idempotency conflict, an unreadable response). */
    CRITICAL,
}

/**
 * What a verifier said. There is no error that means "verified": anything that is not [Verified] can only delay a
 * decision, never cause one.
 */
sealed interface VerificationOutcome {
    data class Verified(
        val evidence: ReferenceEvidence,
    ) : VerificationOutcome

    /** The verifier completed and could not verify the reference (e.g. no such transaction). */
    data class NotVerified(
        val reason: String,
    ) : VerificationOutcome

    /** Accepted but not finished; ask again with [requestId] after [pollAfter]. */
    data class Queued(
        val requestId: String,
        val pollAfter: Duration?,
    ) : VerificationOutcome

    /** No answer. [requestId] is set when the verifier had already accepted the request. */
    data class Unavailable(
        val reason: String,
        val severity: Severity,
        val retryAfter: Duration? = null,
        val requestId: String? = null,
    ) : VerificationOutcome
}

/**
 * Verifies transaction references against the provider's own receipts. Kept apart from [PaymentProvider] because it
 * moves no money: it must never appear in the payout path.
 */
interface ReferenceVerifier {
    val name: String

    fun supports(provider: String): Boolean

    fun verify(request: VerificationRequest): VerificationOutcome

    /** Asks again about a request that was [VerificationOutcome.Queued]. */
    fun poll(
        request: VerificationRequest,
        requestId: String,
    ): VerificationOutcome
}
