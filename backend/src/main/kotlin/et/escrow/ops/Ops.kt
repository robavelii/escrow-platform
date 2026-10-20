package et.escrow.ops

import et.escrow.shared.Money
import java.time.Instant
import java.util.UUID

/**
 * A system-wide switch. [safeValue] is the setting that stops money moving: anyone can move a flag to it at once, as
 * an emergency action; moving it away needs a second operator's approval, enforced by the database.
 */
enum class SystemFlag(
    val key: String,
    val safeValue: Boolean,
) {
    /** When true, the payout worker submits nothing. Checked inside every payout transaction. */
    PAYOUTS_PAUSED("payouts_paused", safeValue = true),

    /** When false, nothing is sent to Verify.ET: deposit-by-reference claims queue and other paths carry deposits. */
    VERIFY_ET_ENABLED("verify_et_enabled", safeValue = false),

    /**
     * When true, a verified reference alone never funds an escrow: every such claim goes to review. Wallet
     * reconciliation sets it, together with [PAYOUTS_PAUSED], when the wallet does not hold what the ledger says.
     */
    VERIFY_ONLY_FUNDING_PAUSED("verify_only_funding_paused", safeValue = true),
}

/** Limits on money in motion. Values are seeded once from configuration; later changes need maker-checker. */
enum class Limit(
    val property: String,
) {
    /** The largest deposit a single escrow may hold. Checked when the escrow is created and again at payout. */
    ESCROW_AMOUNT_MAX("escrow-amount-max"),

    /** Total payouts submitted per local calendar day. Reserved inside the payout transaction. */
    DAILY_PAYOUT_MAX("daily-payout-max"),

    /** Total cash held at providers. New escrows cannot be accepted beyond it. */
    GLOBAL_HELD_MAX("global-held-max"),

    /** The largest deposit a verified reference alone may fund; above it, an operator corroborates (VERIFY_ET_PLAN §4). */
    VERIFY_ONLY_CAP("verify-only-cap"),
}

enum class AlertSeverity { WARNING, CRITICAL }

/** Something an operator must look at. One alert stays open per [kind] and [subject] until it is acknowledged. */
data class Alert(
    val id: UUID,
    val kind: String,
    val subject: String,
    val severity: AlertSeverity,
    val message: String,
    val details: Map<String, Any?>,
    val raisedAt: Instant,
    val lastSeenAt: Instant,
    val occurrences: Int,
    val acknowledgedBy: String?,
    val acknowledgedAt: Instant?,
    val note: String?,
)

/** The approved action no longer fits what it acts on (e.g. the escrow moved on since the request). Nothing changed. */
class ApprovalNotApplicableException(
    id: UUID,
    reason: String?,
) : OpsException("approval $id cannot be carried out: ${reason ?: "the action no longer applies"}")

class AlertNotFoundException(
    id: UUID,
) : OpsException("alert $id not found")

enum class ApprovalStatus { PENDING, APPROVED, REJECTED, CANCELLED }

data class Approval(
    val id: UUID,
    val action: String,
    val payload: Map<String, Any?>,
    val reason: String,
    val requestedBy: String,
    val requestedAt: Instant,
    val status: ApprovalStatus,
    val decidedBy: String?,
    val decidedAt: Instant?,
    val decisionNote: String?,
) {
    fun string(key: String): String = payload[key] as? String ?: throw IllegalArgumentException("approval payload needs '$key'")

    fun long(key: String): Long = (payload[key] as? Number)?.toLong() ?: throw IllegalArgumentException("approval payload needs '$key'")

    fun boolean(key: String): Boolean = payload[key] as? Boolean ?: throw IllegalArgumentException("approval payload needs '$key'")
}

/**
 * Carries out one kind of approved action. [validate] runs when the request is made, so a malformed request is refused
 * before anyone reviews it. [execute] runs in the approving transaction: if it throws, the approval is not recorded.
 */
interface ApprovalHandler {
    val action: String

    fun validate(payload: Map<String, Any?>)

    fun execute(approval: Approval)
}

open class OpsException(
    message: String,
) : RuntimeException(message)

class LimitExceededException(
    val limit: Limit,
    val max: Money,
    val requested: Money,
) : OpsException("${limit.name} of $max would be exceeded by $requested")

class ApprovalNotFoundException(
    id: UUID,
) : OpsException("approval request $id not found")

class IllegalApprovalException(
    message: String,
) : OpsException(message)

class UnknownApprovalActionException(
    action: String,
) : OpsException("no handler for approval action '$action'")
