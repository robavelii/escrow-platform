package et.escrow.payments

import et.escrow.shared.Ids
import et.escrow.shared.Money
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

enum class SimulatedMode {
    /** Pays and answers SUCCEEDED. */
    SUCCEED,

    /** Refuses and answers FAILED. Nothing is paid. */
    FAIL,

    /** The request never arrives: the call throws [ProviderTimeoutException] and a lookup finds nothing. */
    TIMEOUT,

    /** Pays, then the answer is lost: the call throws, but a lookup reports SUCCEEDED. Why blind retries pay twice. */
    SUCCEED_THEN_TIMEOUT,

    /** Accepts and answers PENDING. The payout settles when [SimulatedProvider.settle] is called. */
    PENDING,
}

data class SimulatedPayout(
    val reference: String,
    val providerReference: String,
    val amount: Money,
    val destination: PayoutDestination,
    val status: ProviderStatus,
)

/**
 * An in-memory provider for development and tests. It never moves real money.
 *
 * It keeps its own provider-side books, so a test can check what the provider actually paid, independently of what our
 * database believes. Each submission behaves according to the mode [script]ed for its reference, then for its
 * destination, then [defaultMode].
 * Submissions are idempotent on the reference, like a real provider's idempotency key: a repeat returns the original
 * outcome and never pays twice.
 */
class SimulatedProvider(
    private val defaultMode: SimulatedMode = SimulatedMode.SUCCEED,
    private val latency: Duration = Duration.ZERO,
    override val name: String = NAME,
    override val capabilities: ProviderCapabilities = CAPABILITIES,
) : PaymentProvider {
    private val scripts = ConcurrentHashMap<String, SimulatedMode>()
    private val destinationScripts = ConcurrentHashMap<PayoutDestination, SimulatedMode>()
    private val books = ConcurrentHashMap<String, SimulatedPayout>()
    private val calls = ConcurrentHashMap<String, AtomicInteger>()

    /** Makes the payout with [reference] behave as [mode], whatever the default. */
    fun script(
        reference: String,
        mode: SimulatedMode,
    ) {
        scripts[reference] = mode
    }

    /** Makes every payout to [destination] behave as [mode], unless its reference has its own script. */
    fun script(
        destination: PayoutDestination,
        mode: SimulatedMode,
    ) {
        destinationScripts[destination] = mode
    }

    override fun submitPayout(request: PayoutRequest): ProviderResult {
        calls.computeIfAbsent(request.reference) { AtomicInteger() }.incrementAndGet()
        if (!latency.isZero) Thread.sleep(latency)
        if (!capabilities.canPayOut(request.destination, request.amount)) {
            return ProviderResult(ProviderStatus.FAILED, detail = "destination or amount not supported")
        }
        val mode = scripts[request.reference] ?: destinationScripts[request.destination] ?: defaultMode
        if (mode == SimulatedMode.TIMEOUT && !books.containsKey(request.reference)) throw ProviderTimeoutException(name, request.reference)
        var received = false
        val payout =
            books.computeIfAbsent(request.reference) {
                received = true
                SimulatedPayout(
                    reference = request.reference,
                    providerReference = "SIM-${Ids.newId()}",
                    amount = request.amount,
                    destination = request.destination,
                    status =
                        when (mode) {
                            SimulatedMode.SUCCEED, SimulatedMode.SUCCEED_THEN_TIMEOUT -> ProviderStatus.SUCCEEDED
                            SimulatedMode.FAIL -> ProviderStatus.FAILED
                            SimulatedMode.PENDING -> ProviderStatus.PENDING
                            SimulatedMode.TIMEOUT -> error("unreachable")
                        },
                )
            }
        require(payout.amount == request.amount && payout.destination == request.destination) {
            "reference ${request.reference} was already used for a different payout"
        }
        // Only the first answer is lost; a repeat gets the recorded outcome, as with a real idempotency key.
        if (received && mode == SimulatedMode.SUCCEED_THEN_TIMEOUT) throw ProviderTimeoutException(name, request.reference)
        return payout.toResult()
    }

    override fun lookupPayout(reference: String): ProviderResult = books[reference]?.toResult() ?: ProviderResult(ProviderStatus.NOT_FOUND)

    /** Settles a PENDING payout as paid ([succeeded]) or refused. */
    fun settle(
        reference: String,
        succeeded: Boolean,
    ) {
        books.computeIfPresent(reference) { _, payout ->
            check(payout.status == ProviderStatus.PENDING) { "payout $reference is not pending" }
            payout.copy(status = if (succeeded) ProviderStatus.SUCCEEDED else ProviderStatus.FAILED)
        } ?: throw IllegalArgumentException("no payout with reference $reference")
    }

    /** How many times a payout with [reference] was submitted, whatever happened to each call. */
    fun submissions(reference: String): Int = calls[reference]?.get() ?: 0

    /** Everything the provider has recorded, including refused payouts. */
    fun payouts(): List<SimulatedPayout> = books.values.toList()

    /** Payouts the provider actually paid. */
    fun paid(): List<SimulatedPayout> = books.values.filter { it.status == ProviderStatus.SUCCEEDED }

    private fun SimulatedPayout.toResult() =
        ProviderResult(
            status,
            providerReference = if (status == ProviderStatus.FAILED) null else providerReference,
            detail = if (status == ProviderStatus.FAILED) "refused by simulator" else null,
        )

    companion object {
        const val NAME = "simulated"

        val CAPABILITIES =
            ProviderCapabilities(
                operations = setOf(ProviderOperation.PAYOUT, ProviderOperation.PAYOUT_LOOKUP),
                destinationSchemes = setOf("telebirr", "bank"),
                minPayout = Money.ofCentimes(1),
                maxPayout = Money.ofBirr(1_000_000),
            )
    }
}

/** Registers the simulator only when asked for (`payments.simulated.enabled=true`): it reports payouts it never makes. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "payments.simulated", name = ["enabled"], havingValue = "true")
class SimulatedProviderConfiguration {
    @Bean
    fun simulatedProvider(
        @Value("\${payments.simulated.mode:SUCCEED}") mode: SimulatedMode,
        @Value("\${payments.simulated.latency:PT0S}") latency: Duration,
    ) = SimulatedProvider(mode, latency)
}
