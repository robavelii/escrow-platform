package et.escrow.payments

import et.escrow.escrow.EscrowService
import et.escrow.escrow.EscrowState
import et.escrow.escrow.EscrowView
import et.escrow.ops.Approval
import et.escrow.ops.ApprovalHandler
import et.escrow.ops.Limit
import et.escrow.ops.Limits
import et.escrow.ops.SystemFlag
import et.escrow.ops.SystemFlags
import et.escrow.shared.Money
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.ApplicationEventPublisher
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** What we learned about a payout from its provider. */
sealed interface Observation {
    /** The provider answered a submission or a lookup. */
    data class Answer(
        val result: ProviderResult,
    ) : Observation

    /** No answer: the call threw, timed out, or the provider cannot be asked. Says nothing about whether money moved. */
    data class NoAnswer(
        val reason: String,
    ) : Observation
}

/**
 * Applies an [Observation] to a payout intent and its escrow together, in one transaction. The worker and the resolver
 * both go through here, so they follow the same rules:
 *
 * - SUCCEEDED confirms the payout (intent SUCCEEDED, escrow RELEASED or REFUNDED, in-flight money leaves the provider).
 * - FAILED on a SUBMITTED intent reverses it (intent FAILED, escrow back to *_PENDING, money owed again).
 * - FAILED on an UNKNOWN intent changes nothing. Returning an UNKNOWN payout to pending needs recorded evidence and a
 *   second operator (roadmap 2.4); a provider's word alone is not enough once we have lost track of a payout.
 * - PENDING records the provider's reference; the payout stays in flight.
 * - NOT_FOUND or no answer on a SUBMITTED intent makes it UNKNOWN. On an UNKNOWN intent they change nothing:
 *   a missing record is never proof that nothing was paid.
 *
 * Nothing here ever submits a payout.
 */
@Service
class PayoutSettlement(
    private val intents: PaymentIntents,
    private val escrows: EscrowService,
    private val returns: ReceiptReturns,
    private val limits: Limits,
    private val events: ApplicationEventPublisher,
) {
    @Transactional
    fun apply(
        intentId: UUID,
        observation: Observation,
        actor: String,
    ): IntentStatus {
        val intent = intents.lock(intentId)
        if (intent.status.terminal) return intent.status
        if (intent.status == IntentStatus.PENDING) throw IllegalIntentTransitionException(intentId, intent.status, IntentStatus.UNKNOWN)
        val after = settle(intent, observation, actor)
        if (after != intent.status) events.publishEvent(PayoutSettled(intentId, intent.provider, after))
        return after
    }

    private fun settle(
        intent: PaymentIntent,
        observation: Observation,
        actor: String,
    ): IntentStatus {
        val intentId = intent.id
        val result = (observation as? Observation.Answer)?.result
        return when (result?.status) {
            ProviderStatus.SUCCEEDED -> {
                val succeeded = intents.recordProviderResult(intentId, result, actor)
                if (intent.kind == PayoutKind.RETURN) {
                    returns.confirmed(succeeded, actor)
                } else {
                    escrows.payoutConfirmed(intent.escrowId!!, intentId, intent.provider, succeeded.providerReference!!, actor)
                }
                succeeded.status
            }
            ProviderStatus.FAILED ->
                if (intent.status == IntentStatus.SUBMITTED) {
                    val failed = intents.recordProviderResult(intentId, result, actor)
                    failed(failed, actor, result.detail ?: "refused by provider")
                    limits.releasePayout(intent.amount, intent.submittedAt!!)
                    failed.status
                } else {
                    log.warn("payment intent {} is UNKNOWN and its provider now reports FAILED; needs an operator", intentId)
                    intent.status
                }
            ProviderStatus.PENDING -> intents.recordProviderResult(intentId, result, actor).status
            ProviderStatus.NOT_FOUND, null ->
                if (intent.status == IntentStatus.SUBMITTED) {
                    val reason = (observation as? Observation.NoAnswer)?.reason ?: "provider has no record of the payout"
                    val unknown = intents.markUnknown(intentId, actor, reason)
                    // A return has no state of its own to move: it stays in flight, in the returns queue as UNKNOWN.
                    if (intent.kind != PayoutKind.RETURN) {
                        escrows.payoutOutcomeUnknown(intent.escrowId!!, intentId, intent.provider, actor, reason)
                    }
                    unknown.status
                } else {
                    intent.status
                }
        }
    }

    /** After the intent is FAILED: an escrow's payout is owed again, a return's receipt is unallocated again. */
    private fun failed(
        intent: PaymentIntent,
        actor: String,
        reason: String,
    ) {
        if (intent.kind == PayoutKind.RETURN) {
            returns.failed(intent, actor, reason)
        } else {
            escrows.payoutFailed(intent.escrowId!!, intent.id, intent.provider, actor, reason)
        }
    }

    /**
     * A second operator approved [approval]: the UNKNOWN payout was not made. The intent fails, the escrow returns to
     * pending with the amount owed again, and the day's payout allowance is given back.
     */
    @Transactional
    fun applyNotExecuted(
        intentId: UUID,
        approval: Approval,
    ) {
        val intent = intents.lock(intentId)
        val evidence = approval.string("evidence")
        val actor = approval.decidedBy!!
        val failed = intents.markNotExecuted(intentId, approval.id, actor, evidence)
        failed(failed, actor, "not executed: $evidence")
        limits.releasePayout(intent.amount, intent.submittedAt!!)
        events.publishEvent(PayoutSettled(intentId, intent.provider, IntentStatus.FAILED))
    }

    /**
     * A second operator approved [approval]: the UNKNOWN payout was made, with the provider's reference. It is settled as
     * a provider confirmation would settle it.
     */
    @Transactional
    fun applyExecuted(
        intentId: UUID,
        approval: Approval,
    ): IntentStatus {
        val intent = intents.lock(intentId)
        check(intent.status == IntentStatus.UNKNOWN) { "payment intent $intentId is ${intent.status}, not UNKNOWN" }
        val reference = approval.string("providerReference")
        check(intent.providerReference == null || intent.providerReference == reference) {
            "payment intent $intentId already has the provider reference ${intent.providerReference}"
        }
        val result = ProviderResult(ProviderStatus.SUCCEEDED, reference, "confirmed by operators, approval ${approval.id}")
        return apply(intentId, Observation.Answer(result), approval.decidedBy!!)
    }

    private companion object {
        val log = LoggerFactory.getLogger(PayoutSettlement::class.java)
    }
}

/**
 * PAYOUT_NOT_EXECUTED {intentId, evidence}: maker-checker for returning an UNKNOWN payout to pending, so it can be paid
 * again. The evidence (e.g. the provider's transaction history showing no transfer) is recorded with the decision.
 */
@Component
class PayoutNotExecutedHandler(
    private val settlement: PayoutSettlement,
) : ApprovalHandler {
    override val action = "PAYOUT_NOT_EXECUTED"

    override fun validate(payload: Map<String, Any?>) {
        UUID.fromString(payload["intentId"] as? String ?: throw IllegalArgumentException("PAYOUT_NOT_EXECUTED needs 'intentId'"))
        require((payload["evidence"] as? String)?.isNotBlank() == true) { "PAYOUT_NOT_EXECUTED needs the 'evidence' of non-execution" }
    }

    override fun execute(approval: Approval) {
        validate(approval.payload)
        settlement.applyNotExecuted(UUID.fromString(approval.string("intentId")), approval)
    }
}

/**
 * PAYOUT_EXECUTED {intentId, providerReference, evidence}: maker-checker for settling an UNKNOWN payout as paid, when the
 * provider's own records show the transfer (e.g. the Telebirr receipt for the reference).
 */
@Component
class PayoutExecutedHandler(
    private val settlement: PayoutSettlement,
    private val intents: PaymentIntents,
) : ApprovalHandler {
    override val action = "PAYOUT_EXECUTED"

    override fun validate(payload: Map<String, Any?>) {
        val id =
            (payload["intentId"] as? String)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                ?: throw IllegalArgumentException("PAYOUT_EXECUTED needs 'intentId'")
        require((payload["providerReference"] as? String)?.matches(REFERENCE) == true) {
            "PAYOUT_EXECUTED needs the provider's 'providerReference' (6 to 40 letters and digits)"
        }
        require((payload["evidence"] as? String)?.isNotBlank() == true) { "PAYOUT_EXECUTED needs the 'evidence' that the payout was made" }
        val status = runCatching { intents.find(id).status }.getOrNull()
        require(status == IntentStatus.UNKNOWN) { "payment intent $id is ${status ?: "not found"}, not UNKNOWN" }
    }

    override fun execute(approval: Approval) {
        validate(approval.payload)
        settlement.applyExecuted(UUID.fromString(approval.string("intentId")), approval)
    }

    private companion object {
        val REFERENCE = Regex("^[A-Z0-9]{6,40}$")
    }
}

data class PayoutRun(
    /** True when payouts are paused and nothing was attempted. */
    val paused: Boolean = false,
    val succeeded: Int = 0,
    val failed: Int = 0,
    val pending: Int = 0,
    val unknown: Int = 0,
) {
    val total: Int get() = succeeded + failed + pending + unknown

    operator fun plus(status: IntentStatus) =
        when (status) {
            IntentStatus.SUCCEEDED -> copy(succeeded = succeeded + 1)
            IntentStatus.FAILED -> copy(failed = failed + 1)
            IntentStatus.SUBMITTED, IntentStatus.PENDING -> copy(pending = pending + 1)
            IntentStatus.UNKNOWN -> copy(unknown = unknown + 1)
        }
}

/**
 * Pays out escrows waiting in RELEASE_PENDING or REFUND_PENDING, and receipts operators approved returning.
 *
 * Each payout is two transactions with the provider call between them:
 * 1. [prepareNext] claims an escrow (SKIP LOCKED, so parallel workers never take the same one), creates the intent,
 *    marks it SUBMITTED and moves the escrow and the money in flight, then COMMITS. From here on the payout is visibly
 *    in flight and nothing will submit it again.
 * 2. [execute] calls the provider and hands the answer to [PayoutSettlement]. Any exception or timeout is recorded as
 *    UNKNOWN. If the process dies between the two, the intent stays SUBMITTED and [PayoutResolver] picks it up.
 *
 * A definitive failure returns the escrow to pending and it is retried after [retryDelay], at most [maxAttempts] times;
 * after that it waits for an operator. An UNKNOWN payout is never retried.
 */
@Service
class PayoutWorker(
    private val tx: TransactionTemplate,
    private val escrows: EscrowService,
    private val returns: ReceiptReturns,
    private val intents: PaymentIntents,
    private val providers: PaymentProviders,
    private val settlement: PayoutSettlement,
    private val flags: SystemFlags,
    private val limits: Limits,
    @param:Value("\${payments.payouts.max-attempts:3}") private val maxAttempts: Int,
    @param:Value("\${payments.payouts.retry-delay:PT1M}") private val retryDelay: Duration,
) {
    fun run(
        asOf: Instant = Instant.now(),
        batchSize: Int = 20,
    ): PayoutRun {
        if (providers.names.isEmpty()) return PayoutRun()
        if (flags.isOn(SystemFlag.PAYOUTS_PAUSED)) return PayoutRun(paused = true)
        val skipped = mutableSetOf<UUID>()
        val skippedReturns = mutableSetOf<UUID>()
        var run = PayoutRun()
        while (run.total < batchSize) {
            val intent = prepareNext(asOf, skipped) ?: prepareNextReturn(skippedReturns) ?: break
            run += execute(intent)
        }
        return run
    }

    /**
     * Transaction 1 for a return (RETURN_RECEIPT): submits the oldest PENDING return its provider can pay now and moves
     * its money in flight, then commits. Returns that cannot go now (provider busy or offline, daily limit) are added to
     * [skipped] and stay PENDING. Null when none is left.
     */
    fun prepareNextReturn(skipped: MutableSet<UUID> = mutableSetOf()): PaymentIntent? {
        while (true) {
            val outcome = tx.execute { prepareReturn(skipped) } ?: return null
            when (outcome) {
                is Prepared.Ready -> return outcome.intent
                is Prepared.Skip -> {
                    skipped += outcome.id
                    log.debug("return {} not paid out now: {}", outcome.id, outcome.reason)
                }
            }
        }
    }

    private fun prepareReturn(skipped: Set<UUID>): Prepared? {
        if (flags.lockedValue(SystemFlag.PAYOUTS_PAUSED)) return null
        val intent = intents.claimPendingReturn(skipped) ?: return null
        if (providers.find(intent.provider)?.available() != true) return Prepared.Skip(intent.id, "its provider cannot pay now")
        if (!limits.reservePayout(intent.amount)) return Prepared.Skip(intent.id, "daily payout limit reached")
        val submitted = intents.markSubmitted(intent.id, ACTOR)
        returns.submitted(submitted)
        return Prepared.Ready(submitted)
    }

    /**
     * Transaction 1: claims the next escrow that can be paid now and commits its intent as SUBMITTED. Escrows that cannot
     * be paid yet (no capable provider, cooling down, out of attempts) are added to [skipped]. Null when none is left.
     */
    fun prepareNext(
        asOf: Instant = Instant.now(),
        skipped: MutableSet<UUID> = mutableSetOf(),
    ): PaymentIntent? {
        while (true) {
            val outcome = tx.execute { prepareOne(asOf, skipped) } ?: return null
            when (outcome) {
                is Prepared.Ready -> return outcome.intent
                is Prepared.Skip -> {
                    skipped += outcome.id
                    log.debug("escrow {} not paid out now: {}", outcome.id, outcome.reason)
                }
            }
        }
    }

    /** The provider call, then transaction 2. Never throws for a provider failure; the answer decides the intent's fate. */
    fun execute(intent: PaymentIntent): IntentStatus {
        val observation =
            try {
                Observation.Answer(providers.get(intent.provider).submitPayout(intent.toRequest()))
            } catch (e: Exception) {
                Observation.NoAnswer("${e.javaClass.simpleName}: ${e.message}")
            }
        return try {
            settlement.apply(intent.id, observation, ACTOR)
        } catch (e: RuntimeException) {
            // The answer is lost with this transaction; the intent stays SUBMITTED and the resolver recovers it.
            log.error("could not record the provider's answer for payment intent {}", intent.id, e)
            IntentStatus.SUBMITTED
        }
    }

    private fun prepareOne(
        asOf: Instant,
        skipped: Set<UUID>,
    ): Prepared? {
        // Authoritative check, in the payout transaction: a pause waits for this transaction and stops every later one.
        if (flags.lockedValue(SystemFlag.PAYOUTS_PAUSED)) return null
        val escrow = escrows.claimAwaitingPayout(skipped) ?: return null
        val refund = escrow.state == EscrowState.REFUND_PENDING
        val kind = if (refund) PayoutKind.REFUND else PayoutKind.RELEASE
        val amount = if (refund) escrow.settlement.deposit else escrow.settlement.sellerNet
        if (!amount.isPositive) return Prepared.Skip(escrow.id, "nothing to pay")
        val destination = destination(escrow, refund) ?: return Prepared.Skip(escrow.id, "invalid destination")

        val failures = intents.forEscrow(escrow.id).filter { it.kind == kind && it.status == IntentStatus.FAILED }
        if (failures.size >= maxAttempts) return Prepared.Skip(escrow.id, "out of attempts")
        val lastFailure = failures.mapNotNull { it.completedAt }.maxOrNull()
        if (lastFailure != null && lastFailure > asOf.minus(retryDelay)) return Prepared.Skip(escrow.id, "cooling down")
        val provider = chooseProvider(destination, amount) ?: return Prepared.Skip(escrow.id, "no provider can pay it now")
        if (amount > limits.get(Limit.ESCROW_AMOUNT_MAX)) return Prepared.Skip(escrow.id, "over the per-escrow limit")
        if (!limits.reservePayout(amount)) return Prepared.Skip(escrow.id, "daily payout limit reached")

        val intent = intents.createPayout(NewPayout(escrow.id, kind, amount, provider.name, destination), ACTOR)
        val submitted = intents.markSubmitted(intent.id, ACTOR)
        escrows.payoutSubmitted(escrow.id, intent.id, provider.name, ACTOR)
        return Prepared.Ready(submitted)
    }

    private fun destination(
        escrow: EscrowView,
        refund: Boolean,
    ): PayoutDestination? =
        (if (refund) escrow.refundDestination else escrow.payoutDestination)
            ?.let { runCatching { PayoutDestination(it) }.getOrNull() }

    /** First capable and available provider in registration order; the router (health, limits, cost) replaces this later. */
    private fun chooseProvider(
        destination: PayoutDestination,
        amount: Money,
    ) = providers.capableOfPayout(destination, amount).firstOrNull { it.available() }

    private sealed interface Prepared {
        data class Ready(
            val intent: PaymentIntent,
        ) : Prepared

        data class Skip(
            /** The escrow, or for a return its intent. */
            val id: UUID,
            val reason: String,
        ) : Prepared
    }

    companion object {
        const val ACTOR = "system:payout-worker"
        private val log = LoggerFactory.getLogger(PayoutWorker::class.java)
    }
}

data class ResolverRun(
    val confirmed: Int = 0,
    val failed: Int = 0,
    val markedUnknown: Int = 0,
    /** Still in flight at the provider. */
    val pending: Int = 0,
    /** UNKNOWN and not settled by the lookup: needs an operator. */
    val unresolved: Int = 0,
)

/**
 * Establishes the outcome of payouts we lost track of, by looking them up. It never submits anything.
 *
 * It handles every UNKNOWN intent, and every SUBMITTED intent untouched for [staleAfter]: the worker that submitted it
 * died before recording the answer. [staleAfter] must exceed the longest provider call, or a slow but healthy payout
 * is looked up while the worker still waits for it (still safe: a late success is applied, a late failure waits for an
 * operator). Payouts it cannot settle stay UNKNOWN for an operator.
 */
@Service
class PayoutResolver(
    private val intents: PaymentIntents,
    private val providers: PaymentProviders,
    private val settlement: PayoutSettlement,
    @param:Value("\${payments.resolver.stale-after:PT5M}") private val staleAfter: Duration,
) {
    fun resolve(
        asOf: Instant = Instant.now(),
        batchSize: Int = 100,
    ): ResolverRun {
        var run = ResolverRun()
        for (intent in intents.awaitingResolution(asOf.minus(staleAfter), batchSize)) {
            val before = intent.status
            val after =
                try {
                    settlement.apply(intent.id, lookup(intent), ACTOR)
                } catch (e: RuntimeException) {
                    log.error("could not resolve payment intent {}", intent.id, e)
                    before
                }
            run =
                when {
                    after == IntentStatus.SUCCEEDED -> run.copy(confirmed = run.confirmed + 1)
                    after == IntentStatus.FAILED -> run.copy(failed = run.failed + 1)
                    before == IntentStatus.SUBMITTED && after == IntentStatus.UNKNOWN -> run.copy(markedUnknown = run.markedUnknown + 1)
                    after == IntentStatus.SUBMITTED -> run.copy(pending = run.pending + 1)
                    else -> run.copy(unresolved = run.unresolved + 1)
                }
        }
        return run
    }

    private fun lookup(intent: PaymentIntent): Observation {
        val provider = providers.find(intent.provider) ?: return Observation.NoAnswer("provider ${intent.provider} is not configured")
        if (!provider.capabilities.supports(ProviderOperation.PAYOUT_LOOKUP)) {
            return Observation.NoAnswer("provider ${intent.provider} cannot look up payouts")
        }
        return try {
            Observation.Answer(provider.lookupPayout(intent.toRequest().reference))
        } catch (e: Exception) {
            Observation.NoAnswer("lookup failed: ${e.javaClass.simpleName}")
        }
    }

    companion object {
        const val ACTOR = "system:payout-resolver"
        private val log = LoggerFactory.getLogger(PayoutResolver::class.java)
    }
}

@Component
@ConditionalOnProperty(prefix = "payments.payouts", name = ["enabled"], havingValue = "true", matchIfMissing = true)
class PayoutWorkerJob(
    private val worker: PayoutWorker,
) {
    @Scheduled(fixedDelayString = "\${payments.payouts.interval:PT10S}", initialDelayString = "\${payments.payouts.initial-delay:PT30S}")
    fun run() {
        val run = worker.run()
        if (run.total > 0) {
            log.info("payouts: {} succeeded, {} failed, {} pending, {} unknown", run.succeeded, run.failed, run.pending, run.unknown)
        }
    }

    private companion object {
        val log = LoggerFactory.getLogger(PayoutWorkerJob::class.java)
    }
}

@Component
@ConditionalOnProperty(prefix = "payments.resolver", name = ["enabled"], havingValue = "true", matchIfMissing = true)
class PayoutResolverJob(
    private val resolver: PayoutResolver,
) {
    @Scheduled(fixedDelayString = "\${payments.resolver.interval:PT1M}", initialDelayString = "\${payments.resolver.initial-delay:PT1M}")
    fun run() {
        val run = resolver.resolve()
        if (run.confirmed + run.failed + run.markedUnknown > 0) {
            log.info("payout resolver: {} confirmed, {} failed, {} now unknown", run.confirmed, run.failed, run.markedUnknown)
        }
        if (run.unresolved > 0) log.warn("payout resolver: {} payouts still unresolved and need an operator", run.unresolved)
    }

    private companion object {
        val log = LoggerFactory.getLogger(PayoutResolverJob::class.java)
    }
}
