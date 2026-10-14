package et.escrow.payments

import et.escrow.shared.Money
import org.springframework.stereotype.Service
import java.util.UUID

/** What a provider can do. Payment rails differ widely, so callers check this before choosing one. */
enum class ProviderOperation {
    PAYOUT,

    /** Reports a payout's outcome by our reference. Without it, an UNKNOWN payout can only be resolved by an operator. */
    PAYOUT_LOOKUP,
}

data class ProviderCapabilities(
    val operations: Set<ProviderOperation>,
    /** Destination schemes the provider can pay into, such as `telebirr` or `bank`. */
    val destinationSchemes: Set<String>,
    val minPayout: Money,
    val maxPayout: Money,
) {
    init {
        require(minPayout.isPositive) { "minimum payout must be positive" }
        require(maxPayout >= minPayout) { "maximum payout must be at least the minimum" }
    }

    fun supports(operation: ProviderOperation) = operation in operations

    fun canPayOut(
        destination: PayoutDestination,
        amount: Money,
    ) = supports(ProviderOperation.PAYOUT) && destination.scheme in destinationSchemes && amount in minPayout..maxPayout
}

data class PayoutRequest(
    val intentId: UUID,
    val amount: Money,
    val destination: PayoutDestination,
) {
    /**
     * Sent to the provider as its idempotency key and merchant reference: a repeated submission can never pay twice,
     * and a lookup finds the payout even when the submission's answer was lost.
     */
    val reference: String get() = intentId.toString()
}

enum class ProviderStatus {
    /** The money reached the destination. */
    SUCCEEDED,

    /** Accepted and not yet settled. */
    PENDING,

    /** The provider guarantees nothing was paid and nothing will be. */
    FAILED,

    /** Lookup only: the provider has no record of the reference. Not proof that nothing was paid; records can lag. */
    NOT_FOUND,
}

data class ProviderResult(
    val status: ProviderStatus,
    val providerReference: String? = null,
    /** Provider's reason or message. Must never carry PINs, phone numbers or other personal data. */
    val detail: String? = null,
) {
    init {
        if (status == ProviderStatus.SUCCEEDED || status == ProviderStatus.PENDING) {
            require(!providerReference.isNullOrBlank()) { "a $status result needs the provider's reference" }
        }
        require(providerReference == null || providerReference.length in 1..200) { "provider reference must be 1..200 characters" }
    }
}

/**
 * A payment rail: an aggregator, a mobile-money API, a bank, the device gateway, or an operator doing it by hand.
 *
 * The contract every adapter must keep, because money safety depends on it:
 * - [submitPayout] is idempotent on [PayoutRequest.reference]. A repeat returns the original outcome and never pays twice.
 * - [submitPayout] returns FAILED only when the provider guarantees nothing was or will be paid. Any thrown exception
 *   (timeout, dropped connection, unreadable response) means the outcome is unknown: the caller records the payout as
 *   UNKNOWN and resolves it with [lookupPayout], never by submitting again.
 * - [lookupPayout] is read-only and safe to call any number of times.
 */
interface PaymentProvider {
    /**
     * Stable identifier used in ledger account codes and stored on intents, e.g. `chapa`, `simulated`, or
     * `telebirr:main` for a provider that pays from one of several wallets.
     */
    val name: String

    val capabilities: ProviderCapabilities

    /** Asks the provider to pay out [request]. Returns SUCCEEDED, PENDING or FAILED; throws when the outcome is unknown. */
    fun submitPayout(request: PayoutRequest): ProviderResult

    /** Reports what the provider knows about the payout with [reference]. */
    fun lookupPayout(reference: String): ProviderResult

    /**
     * Whether the provider can take a payout right now. The worker skips a provider that cannot, without counting it
     * as a failed attempt: e.g. the device gateway while its phone is offline or busy with another payout.
     */
    fun available(): Boolean = true
}

/** The configured payment providers, by name. */
@Service
class PaymentProviders(
    providers: List<PaymentProvider>,
) {
    private val byName: Map<String, PaymentProvider> =
        providers.associateBy { it.name }.also { unique ->
            require(unique.size == providers.size) { "payment provider names must be unique: ${providers.map { it.name }}" }
            unique.keys.forEach { require(NAME.matches(it)) { "invalid payment provider name: '$it'" } }
        }

    val names: Set<String> get() = byName.keys

    fun get(name: String): PaymentProvider = find(name) ?: throw UnknownProviderException(name)

    /** The provider called [name], or null when it is not configured (e.g. retired since a payout was submitted). */
    fun find(name: String): PaymentProvider? = byName[name]

    /** Providers able to pay [amount] to [destination], in registration order. A router ranks them by health and cost later. */
    fun capableOfPayout(
        destination: PayoutDestination,
        amount: Money,
    ): List<PaymentProvider> = byName.values.filter { it.capabilities.canPayOut(destination, amount) }

    private companion object {
        val NAME = Regex("^[a-z0-9][a-z0-9_-]*(:[a-z0-9][a-z0-9_-]*)?$")
    }
}
