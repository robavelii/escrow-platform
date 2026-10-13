package et.escrow.recon

import et.escrow.audit.AuditTrail
import et.escrow.ledger.AccountCode
import et.escrow.ledger.LedgerService
import et.escrow.ops.AlertSeverity
import et.escrow.ops.Alerts
import et.escrow.ops.SystemFlag
import et.escrow.ops.SystemFlags
import et.escrow.payments.PayoutSettled
import et.escrow.shared.Ids
import et.escrow.shared.Money
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.event.TransactionPhase
import org.springframework.transaction.event.TransactionalEventListener
import org.springframework.transaction.support.TransactionTemplate
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Continuous wallet reconciliation (DEVICE_GATEWAY_PLAN §5): compares each Telebirr wallet's observed balance with the
 * ledger, every 15 minutes, after every payout, and whenever a new balance is observed.
 *
 * The wallet's ledger accounts are `asset:provider:telebirr:{wallet}` (cash) and
 * `clearing:payouts_in_flight:telebirr:{wallet}` (payouts handed over, outcome not yet recorded). Both are read as they
 * stood at the observation's moment ([LedgerService.balanceAsOf]): money reaches the wallet before the ledger records
 * it, and a payout leaves the ledger's in-flight account only once its outcome is known, so the wallet must hold
 * between `cash - inFlight` and `cash`.
 *
 * - **Shortfall** (less than that, by even one centime): pauses payouts and verify-only funding at once and raises a
 *   critical alert.
 * - **Stale** (no observation within [maxObservationAge]): the same. A wallet nobody can see is not known to be whole.
 * - **Surplus** (more): normally a deposit not yet recorded. A warning alert once it has lasted [surplusGrace].
 * - A reconciliation that cannot run at all fails closed: pause and alert.
 *
 * Nothing here ever resumes anything: lifting a pause is maker-checker (SET_FLAG), and a later run re-pauses while the
 * wallet is still short.
 */
@Service
class WalletReconciliation(
    private val jdbc: JdbcClient,
    private val ids: Ids,
    private val ledger: LedgerService,
    private val flags: SystemFlags,
    private val alerts: Alerts,
    private val audit: AuditTrail,
    transactionManager: PlatformTransactionManager,
    @Value("\${payments.telebirr.wallet-id:}") walletId: String,
    @param:Value("\${recon.max-observation-age:PT30M}") private val maxObservationAge: Duration,
    @param:Value("\${recon.surplus-grace:PT2H}") private val surplusGrace: Duration,
) {
    /** The wallets reconciled on schedule and after payouts. */
    val wallets: List<String> = listOfNotNull(walletId.ifBlank { null }).onEach(::requireWallet)

    // Its own transaction: callers include an after-commit listener, where joining the finished transaction would
    // silently write nothing.
    private val separate =
        TransactionTemplate(transactionManager).apply {
            propagationBehavior =
                TransactionDefinition.PROPAGATION_REQUIRES_NEW
        }

    /**
     * Records a balance seen at [observedAt] and reconciles the wallet against that balance, in the same transaction.
     * Each observation is judged on its own, not only the latest: an operator's reading that shows a shortfall still
     * pauses even if the device has since reported a balance that hides it.
     */
    @Transactional
    fun record(
        wallet: String,
        balance: Money,
        observedAt: Instant,
        source: BalanceSource,
        observedBy: String,
        asOf: Instant = Instant.now(),
    ): Reconciliation {
        requireWallet(wallet)
        if (balance.isNegative) throw InvalidObservationException("a wallet balance cannot be negative")
        if (observedAt > asOf.plus(CLOCK_SKEW)) throw InvalidObservationException("the balance is dated in the future")
        if (observedAt < asOf.minus(maxObservationAge)) {
            throw InvalidObservationException("the balance is older than $maxObservationAge and cannot be reconciled")
        }
        val id = ids.next()
        jdbc
            .sql(
                """
                INSERT INTO wallet_balance_observations (id, wallet, balance, observed_at, source, observed_by)
                VALUES (:id, :wallet, :balance, :observedAt, :source, :observedBy)
                """.trimIndent(),
            ).param("id", id)
            .param("wallet", wallet)
            .param("balance", balance.centimes)
            .param("observedAt", Timestamp.from(observedAt))
            .param("source", source.name)
            .param("observedBy", observedBy)
            .update()
        audit.record(
            OBSERVATION,
            id.toString(),
            observedBy,
            "RECORDED",
            after =
                mapOf(
                    "wallet" to wallet,
                    "balance" to balance.toPlainString(),
                    "observedAt" to observedAt.toString(),
                    "source" to source.name,
                ),
        )
        return reconcileIn(wallet, ReconTrigger.OBSERVATION, asOf, BalanceObservation(id, wallet, balance, observedAt, source, observedBy))
    }

    /** Reconciles one wallet against its latest observation, in a transaction of its own. */
    fun reconcile(
        wallet: String,
        trigger: ReconTrigger,
        asOf: Instant = Instant.now(),
    ): Reconciliation {
        requireWallet(wallet)
        return separate.execute { reconcileIn(wallet, trigger, asOf) }
    }

    /** Reconciles every configured wallet. Never throws: a wallet that cannot be reconciled is paused instead. */
    fun reconcileAll(
        trigger: ReconTrigger,
        asOf: Instant = Instant.now(),
    ): List<Reconciliation> =
        wallets.mapNotNull { wallet ->
            try {
                reconcile(wallet, trigger, asOf)
            } catch (e: RuntimeException) {
                failClosed(wallet, e)
                null
            }
        }

    @Transactional(readOnly = true)
    fun latest(wallet: String): Reconciliation? =
        jdbc
            .sql("SELECT * FROM wallet_reconciliations WHERE wallet = :wallet ORDER BY id DESC LIMIT 1")
            .param("wallet", wallet)
            .query { rs, _ -> rs.toReconciliation() }
            .optional()
            .orElse(null)

    @Transactional(readOnly = true)
    fun latestObservation(wallet: String): BalanceObservation? =
        jdbc
            .sql("SELECT * FROM wallet_balance_observations WHERE wallet = :wallet ORDER BY observed_at DESC, recorded_at DESC LIMIT 1")
            .param("wallet", wallet)
            .query { rs, _ -> rs.toObservation() }
            .optional()
            .orElse(null)

    /** Reconciles [wallet] against [recorded], or against its latest observation when there is none. */
    private fun reconcileIn(
        wallet: String,
        trigger: ReconTrigger,
        asOf: Instant,
        recorded: BalanceObservation? = null,
    ): Reconciliation {
        // One reconciliation per wallet at a time, so results are recorded in the order they were computed.
        jdbc
            .sql("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))")
            .param("key", "wallet-reconciliation:$wallet")
            .query()
            .singleValue()
        val observation = recorded ?: latestObservation(wallet)
        if (observation == null || observation.observedAt < asOf.minus(maxObservationAge)) {
            val stale = insert(wallet, trigger, ReconStatus.STALE, null, null, null, asOf)
            val since = observation?.observedAt?.toString() ?: "ever"
            pause(wallet, "no balance observed for wallet $wallet since $since")
            alerts.raise(
                KIND_STALE,
                wallet,
                AlertSeverity.CRITICAL,
                "No balance observed for wallet $wallet since $since: payouts and verify-only funding are paused",
                mapOf("wallet" to wallet, "lastObservedAt" to observation?.observedAt?.toString(), "reconciliation" to stale.id),
                ACTOR,
            )
            return stale
        }

        val cash = ledgerAt(cashAccount(wallet), observation.observedAt)
        val inFlight = ledgerAt(inFlightAccount(wallet), observation.observedAt)
        val result = insert(wallet, trigger, null, observation, cash, inFlight, asOf)
        when (result.status) {
            ReconStatus.SHORTFALL -> {
                val missing = -(result.difference ?: Money.ZERO)
                pause(wallet, "wallet $wallet is $missing short of the ledger")
                alerts.raise(
                    KIND_SHORTFALL,
                    wallet,
                    AlertSeverity.CRITICAL,
                    "Wallet $wallet holds ${observation.balance} but the ledger needs at least ${cash - inFlight}: $missing missing. " +
                        "Payouts and verify-only funding are paused.",
                    details(result),
                    ACTOR,
                )
            }
            ReconStatus.SURPLUS ->
                if (surplusSince(wallet) <= asOf.minus(surplusGrace)) {
                    alerts.raise(
                        KIND_SURPLUS,
                        wallet,
                        AlertSeverity.WARNING,
                        "Wallet $wallet has held ${result.difference} more than the ledger for over $surplusGrace: an unrecorded deposit?",
                        details(result),
                        ACTOR,
                    )
                }
            ReconStatus.MATCHED, ReconStatus.STALE -> Unit
        }
        if (result.status != ReconStatus.MATCHED) log.warn("wallet {} reconciliation: {} by {}", wallet, result.status, result.difference)
        return result
    }

    /**
     * Inserts a result. For a non-stale result the status and difference are computed by the database, which also
     * enforces them (wallet_reconciliations_consistent): the rule lives in one place.
     */
    private fun insert(
        wallet: String,
        trigger: ReconTrigger,
        staleStatus: ReconStatus?,
        observation: BalanceObservation?,
        cash: Money?,
        inFlight: Money?,
        asOf: Instant,
    ): Reconciliation =
        jdbc
            .sql(
                """
                WITH v (observed, cash, in_flight) AS (SELECT CAST(:observed AS bigint), CAST(:cash AS bigint), CAST(:inFlight AS bigint))
                INSERT INTO wallet_reconciliations (wallet, trigger, status, observation_id, observed, ledger_cash, in_flight, difference, run_at)
                SELECT :wallet, :trigger,
                       coalesce(CAST(:stale AS text), CASE WHEN observed < cash - in_flight THEN 'SHORTFALL'
                                             WHEN observed > cash THEN 'SURPLUS' ELSE 'MATCHED' END),
                       CAST(:observation AS uuid), observed, cash, in_flight,
                       CASE WHEN CAST(:stale AS text) IS NOT NULL THEN NULL
                            WHEN observed < cash - in_flight THEN observed - (cash - in_flight)
                            WHEN observed > cash THEN observed - cash ELSE 0 END,
                       :runAt
                FROM v
                RETURNING *
                """.trimIndent(),
            ).param("observed", observation?.balance?.centimes)
            .param("cash", cash?.centimes)
            .param("inFlight", inFlight?.centimes)
            .param("wallet", wallet)
            .param("trigger", trigger.name)
            .param("stale", staleStatus?.name)
            .param("observation", observation?.id)
            .param("runAt", Timestamp.from(asOf))
            .query { rs, _ -> rs.toReconciliation() }
            .single()

    /** When the wallet's current run of SURPLUS results began. */
    private fun surplusSince(wallet: String): Instant =
        jdbc
            .sql(
                """
                SELECT min(run_at) FROM wallet_reconciliations
                WHERE wallet = :wallet AND status = 'SURPLUS'
                  AND id > coalesce((SELECT max(id) FROM wallet_reconciliations WHERE wallet = :wallet AND status <> 'SURPLUS'), 0)
                """.trimIndent(),
            ).param("wallet", wallet)
            .query(Timestamp::class.java)
            .single()
            .toInstant()

    private fun pause(
        wallet: String,
        reason: String,
    ) {
        flags.makeSafe(SystemFlag.PAYOUTS_PAUSED, ACTOR, reason)
        flags.makeSafe(SystemFlag.VERIFY_ONLY_FUNDING_PAUSED, ACTOR, reason)
        log.error("wallet {}: payouts and verify-only funding paused: {}", wallet, reason)
    }

    private fun failClosed(
        wallet: String,
        cause: RuntimeException,
    ) {
        log.error("wallet {} could not be reconciled", wallet, cause)
        try {
            separate.executeWithoutResult {
                pause(wallet, "reconciliation of wallet $wallet failed")
                alerts.raise(
                    KIND_FAILED,
                    wallet,
                    AlertSeverity.CRITICAL,
                    "Wallet $wallet could not be reconciled (${cause.javaClass.simpleName}): payouts and verify-only funding are paused",
                    mapOf("wallet" to wallet, "error" to cause.javaClass.simpleName),
                    ACTOR,
                )
            }
        } catch (e: RuntimeException) {
            log.error("wallet {} could not be paused after a failed reconciliation", wallet, e)
        }
    }

    /** A wallet with no ledger account yet has never had anything recorded: zero. */
    private fun ledgerAt(
        code: AccountCode,
        at: Instant,
    ): Money = if (ledger.findAccount(code) == null) Money.ZERO else ledger.balanceAsOf(code, at)

    private fun details(result: Reconciliation) =
        mapOf(
            "wallet" to result.wallet,
            "reconciliation" to result.id,
            "observed" to result.observed?.toPlainString(),
            "ledgerCash" to result.ledgerCash?.toPlainString(),
            "inFlight" to result.inFlight?.toPlainString(),
            "difference" to result.difference?.toPlainString(),
        )

    private fun ResultSet.toReconciliation(): Reconciliation {
        fun money(column: String) = getLong(column).let { if (wasNull()) null else Money.ofCentimes(it) }
        return Reconciliation(
            id = getLong("id"),
            wallet = getString("wallet"),
            trigger = ReconTrigger.valueOf(getString("trigger")),
            status = ReconStatus.valueOf(getString("status")),
            observationId = getObject("observation_id", UUID::class.java),
            observed = money("observed"),
            ledgerCash = money("ledger_cash"),
            inFlight = money("in_flight"),
            difference = money("difference"),
            runAt = getTimestamp("run_at").toInstant(),
        )
    }

    private fun ResultSet.toObservation() =
        BalanceObservation(
            id = getObject("id", UUID::class.java),
            wallet = getString("wallet"),
            balance = Money.ofCentimes(getLong("balance")),
            observedAt = getTimestamp("observed_at").toInstant(),
            source = BalanceSource.valueOf(getString("source")),
            observedBy = getString("observed_by"),
        )

    companion object {
        const val ACTOR = "system:wallet-reconciliation"
        const val OBSERVATION = "wallet_balance_observation"
        const val KIND_SHORTFALL = "WALLET_SHORTFALL"
        const val KIND_SURPLUS = "WALLET_SURPLUS"
        const val KIND_STALE = "WALLET_BALANCE_STALE"
        const val KIND_FAILED = "WALLET_RECONCILIATION_FAILED"

        /** A device's or operator's clock may run slightly ahead of ours. */
        val CLOCK_SKEW: Duration = Duration.ofMinutes(1)

        private val WALLET = Regex("^[a-z0-9][a-z0-9_-]*$")
        private val log = LoggerFactory.getLogger(WalletReconciliation::class.java)

        fun cashAccount(wallet: String) = AccountCode("asset:provider:telebirr:$wallet")

        fun inFlightAccount(wallet: String) = AccountCode("clearing:payouts_in_flight:telebirr:$wallet")

        private fun requireWallet(wallet: String) = require(WALLET.matches(wallet)) { "invalid wallet id" }
    }
}

/** Every 15 minutes. */
@Component
@ConditionalOnProperty(prefix = "recon", name = ["enabled"], havingValue = "true", matchIfMissing = true)
class WalletReconciliationJob(
    private val reconciliation: WalletReconciliation,
) {
    @Scheduled(fixedDelayString = "\${recon.interval:PT15M}", initialDelayString = "\${recon.initial-delay:PT1M}")
    fun run() {
        reconciliation.reconcileAll(ReconTrigger.SCHEDULE)
    }
}

/** After every payout whose outcome changed, once that change has committed. */
@Component
class PayoutReconciliationListener(
    private val reconciliation: WalletReconciliation,
) {
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    fun on(event: PayoutSettled) {
        reconciliation.reconcileAll(ReconTrigger.PAYOUT)
    }
}
