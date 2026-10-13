package et.escrow.recon

import et.escrow.shared.Money
import java.time.Instant
import java.util.UUID

/** Who saw a wallet balance: the device (a `*127#` balance check, or the balance in a Telebirr SMS) or an operator. */
enum class BalanceSource { DEVICE_USSD, DEVICE_SMS, OPERATOR }

/** What started a reconciliation: the 15-minute schedule, a new balance observation, or a payout that settled. */
enum class ReconTrigger { SCHEDULE, OBSERVATION, PAYOUT }

enum class ReconStatus {
    /** The wallet holds what the ledger says, allowing for payouts whose outcome is not yet recorded. */
    MATCHED,

    /** The wallet holds less than the ledger says it must: money is missing. Pauses payouts and verify-only funding. */
    SHORTFALL,

    /** The wallet holds more than the ledger says: usually a deposit not yet recorded. Alerts if it persists. */
    SURPLUS,

    /** No balance observed recently enough to reconcile against. Treated like a shortfall: nothing can be checked. */
    STALE,
}

data class BalanceObservation(
    val id: UUID,
    val wallet: String,
    val balance: Money,
    val observedAt: Instant,
    val source: BalanceSource,
    val observedBy: String,
)

/**
 * One comparison of a wallet with the ledger. At the observation's moment the ledger says the wallet holds [ledgerCash],
 * of which [inFlight] went to payouts whose outcome is not yet recorded, so the wallet must hold between
 * `ledgerCash - inFlight` and `ledgerCash`. [difference] is how far [observed] lies outside that range (negative for a
 * shortfall), zero inside it. All four are null when [status] is STALE.
 */
data class Reconciliation(
    val id: Long,
    val wallet: String,
    val trigger: ReconTrigger,
    val status: ReconStatus,
    val observationId: UUID?,
    val observed: Money?,
    val ledgerCash: Money?,
    val inFlight: Money?,
    val difference: Money?,
    val runAt: Instant,
)

class InvalidObservationException(
    message: String,
) : RuntimeException(message)
