package et.escrow.devices

import et.escrow.audit.AuditTrail
import et.escrow.ops.AlertSeverity
import et.escrow.ops.Alerts
import et.escrow.ops.SystemFlag
import et.escrow.ops.SystemFlags
import et.escrow.payments.DepositMatcher
import et.escrow.payments.ReferenceEvidence
import et.escrow.payments.ReferenceVerifier
import et.escrow.payments.Severity
import et.escrow.payments.VerificationOutcome
import et.escrow.payments.VerificationRequest
import et.escrow.shared.Money
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** What Telebirr's receipt says about a device payout's debit SMS. */
sealed interface PayoutReceiptDecision {
    data object Confirmed : PayoutReceiptDecision

    /** The receipt contradicts the payout: the SMS was not this payout's, or it was forged. */
    data class Contradicts(
        val reason: String,
    ) : PayoutReceiptDecision

    /** The receipt does not show enough to tell. */
    data class Unconfirmed(
        val reason: String,
    ) : PayoutReceiptDecision
}

/** What the payout was, as the backend locked it before the device dialled. */
data class LockedPayout(
    val amount: Money,
    /** The payout destination, `09…` or `2519…`. */
    val recipient: String,
    val startedAt: Instant,
) {
    override fun toString() = "LockedPayout($amount)"
}

/**
 * The checks of VERIFY_ET_PLAN §5, as a pure function: the receipt confirms a payout only when it is Telebirr's, for
 * the transaction in the SMS, for exactly the amount, to the locked destination, from our wallet (by name, when both
 * are known), and dated after the payout started.
 */
object PayoutReceiptCheck {
    val CLOCK_SKEW: Duration = Duration.ofMinutes(5)

    fun decide(
        evidence: ReferenceEvidence,
        transactionId: String,
        payout: LockedPayout,
        walletName: String?,
        now: Instant,
    ): PayoutReceiptDecision {
        if (evidence.provider != "telebirr") return PayoutReceiptDecision.Contradicts("the receipt is not a Telebirr receipt")
        if (evidence.reference != transactionId) return PayoutReceiptDecision.Contradicts("the receipt is for another transaction")
        if (evidence.amount != payout.amount) {
            return PayoutReceiptDecision.Contradicts("the receipt is for ${evidence.amount}, the payout was ${payout.amount}")
        }
        when (DepositMatcher.receiverMatches(evidence.receiverAccount, payout.recipient)) {
            false -> return PayoutReceiptDecision.Contradicts("the receipt's receiver is not the payout destination")
            null -> return PayoutReceiptDecision.Unconfirmed("the receipt does not show enough of the receiver's number")
            true -> Unit
        }
        if (walletName != null && evidence.senderName != null && normal(walletName) != normal(evidence.senderName)) {
            return PayoutReceiptDecision.Contradicts("the receipt's sender is not our wallet")
        }
        if (evidence.transactionTime < payout.startedAt.minus(CLOCK_SKEW)) {
            return PayoutReceiptDecision.Contradicts("the transfer happened before the payout started")
        }
        if (evidence.transactionTime > now.plus(CLOCK_SKEW)) return PayoutReceiptDecision.Contradicts("the receipt is dated in the future")
        return PayoutReceiptDecision.Confirmed
    }

    private fun normal(name: String) =
        name
            .trim()
            .lowercase()
            .split(Regex("\\s+"))
            .joinToString(" ")
}

data class VerificationRun(
    val verified: Int = 0,
    val refused: Int = 0,
    val waiting: Int = 0,
) {
    val total: Int get() = verified + refused + waiting
}

/**
 * Checks the debit SMS of device payouts with Verify.ET before they count as sent (VERIFY_ET_PLAN §5), wherever a
 * Verify.ET key is configured ([DeviceGateway.verifyPayouts]).
 *
 * [DeviceGateway] hands over each corroborating SMS as a PENDING check. [processDue] leases one (SKIP LOCKED), asks
 * Verify.ET outside any transaction, decides in one transaction, then settles the payout:
 *
 * - **Confirmed** ([PayoutReceiptCheck]): VERIFIED; the payout is SUCCEEDED.
 * - **Contradicted**: MISMATCH. The SMS was not this payout's or was forged, so money may leave twice: payouts are
 *   paused and the device quarantined, like any other contradiction. The payout stays UNKNOWN for operators.
 * - **Not found** for [notFoundAfter]: NOT_FOUND and a critical alert. A missing receipt is never proof that the
 *   payout was not sent: it stays UNKNOWN, and nothing is ever dialled again.
 * - Verify.ET down or switched off: the check waits and retries, and operators are alerted after [alertAfter].
 */
@Service
class PayoutVerifications(
    private val jdbc: JdbcClient,
    private val tx: TransactionTemplate,
    private val gateway: DeviceGateway,
    private val verifiers: List<ReferenceVerifier>,
    private val alerts: Alerts,
    private val flags: SystemFlags,
    private val devices: Devices,
    private val audit: AuditTrail,
    @Value("\${payments.telebirr.wallet-name:}") walletName: String,
    @param:Value("\${payments.payout-verification.not-found-after:PT30M}") private val notFoundAfter: Duration,
    @param:Value("\${payments.payout-verification.not-found-recheck:PT2M}") private val notFoundRecheck: Duration,
    @param:Value("\${payments.payout-verification.alert-after:PT30M}") private val alertAfter: Duration,
    @param:Value("\${payments.payout-verification.lease:PT2M}") private val lease: Duration,
) {
    private val walletName = walletName.ifBlank { null }

    fun processDue(
        asOf: Instant = Instant.now(),
        batchSize: Int = 20,
    ): VerificationRun {
        var run = VerificationRun()
        while (run.total < batchSize) {
            val check = tx.execute { leaseNext(asOf) } ?: break
            val outcome = consult(check)
            val status = tx.execute { decide(check, outcome, asOf) }
            if (status != PENDING) {
                try {
                    gateway.settle(check.commandId)
                } catch (e: RuntimeException) {
                    // The resolver looks the payout up again; nothing is lost.
                    log.error("could not settle device command {} after its verification", check.commandId, e)
                }
            }
            run =
                when (status) {
                    VERIFIED -> run.copy(verified = run.verified + 1)
                    PENDING -> run.copy(waiting = run.waiting + 1)
                    else -> run.copy(refused = run.refused + 1)
                }
        }
        return run
    }

    @Transactional(readOnly = true)
    fun status(commandId: UUID): String? =
        jdbc
            .sql("SELECT status FROM payout_verifications WHERE command_id = :id")
            .param("id", commandId)
            .query(String::class.java)
            .optional()
            .orElse(null)

    private class Check(
        val commandId: UUID,
        val transactionId: String,
        val requestId: String?,
        val attempts: Int,
        val notFoundSince: Instant?,
        val createdAt: Instant,
        val alertedAt: Instant?,
        val version: Long,
        val deviceId: UUID,
        val intentId: UUID,
        val payout: LockedPayout,
    ) {
        override fun toString() = "Check($commandId)"

        fun request() = VerificationRequest(commandId, TELEBIRR, transactionId)
    }

    private fun leaseNext(asOf: Instant): Check? {
        val due =
            jdbc
                .sql(
                    """
                    SELECT v.*, c.device_id, c.intent_id, c.amount, c.recipient, c.started_at
                    FROM payout_verifications v JOIN device_commands c ON c.id = v.command_id
                    WHERE v.status = 'PENDING' AND v.next_check_at <= :asOf
                    ORDER BY v.next_check_at
                    LIMIT 1
                    FOR UPDATE OF v SKIP LOCKED
                    """.trimIndent(),
                ).param("asOf", Timestamp.from(asOf))
                .query { rs, _ -> rs.toCheck() }
                .optional()
                .orElse(null) ?: return null
        update(due, nextCheck = asOf.plus(lease), attemptsDelta = 1)
        return lock(due.commandId)
    }

    /** The verifier call, outside any transaction. Never throws. */
    private fun consult(check: Check): VerificationOutcome {
        val verifier =
            verifiers.firstOrNull { it.supports(TELEBIRR) }
                ?: return VerificationOutcome.Unavailable("no Telebirr verifier is configured", Severity.CRITICAL)
        return try {
            val requestId = check.requestId
            if (requestId != null) verifier.poll(check.request(), requestId) else verifier.verify(check.request())
        } catch (e: Exception) {
            VerificationOutcome.Unavailable("verifier failed: ${e.javaClass.simpleName}", Severity.TRANSIENT, requestId = check.requestId)
        }
    }

    private fun decide(
        leased: Check,
        outcome: VerificationOutcome,
        asOf: Instant,
    ): String {
        val check = lock(leased.commandId) ?: return PENDING
        if (check.version != leased.version) return PENDING // another processor took over after the lease ran out
        return when (outcome) {
            is VerificationOutcome.Verified ->
                when (val decision = PayoutReceiptCheck.decide(outcome.evidence, check.transactionId, check.payout, walletName, asOf)) {
                    PayoutReceiptDecision.Confirmed -> finish(check, VERIFIED, "Telebirr's receipt confirms the payout", outcome.evidence)
                    is PayoutReceiptDecision.Contradicts -> {
                        contradiction(check, decision.reason)
                        finish(check, MISMATCH, decision.reason, outcome.evidence)
                    }
                    is PayoutReceiptDecision.Unconfirmed -> {
                        alert(
                            check,
                            AlertSeverity.WARNING,
                            "Telebirr's receipt for the payout's debit SMS cannot confirm it: ${decision.reason}",
                        )
                        finish(check, MISMATCH, decision.reason, outcome.evidence)
                    }
                }
            is VerificationOutcome.NotVerified -> {
                val since = check.notFoundSince ?: asOf
                if (Duration.between(since, asOf) >= notFoundAfter) {
                    alert(
                        check,
                        AlertSeverity.CRITICAL,
                        "Telebirr has no receipt for the payout's debit SMS after $notFoundAfter: the SMS may be forged. " +
                            "The payout stays UNKNOWN; never pay it again without checking the wallet's history",
                    )
                    finish(check, NOT_FOUND, "no Telebirr receipt for the transaction: ${outcome.reason}")
                } else {
                    update(
                        check,
                        nextCheck = asOf.plus(notFoundRecheck),
                        notFoundSince = since,
                        clearRequest = true,
                        error = outcome.reason,
                    )
                }
            }
            is VerificationOutcome.Queued ->
                update(check, nextCheck = asOf.plus(outcome.pollAfter ?: POLL), requestId = outcome.requestId)
            is VerificationOutcome.Unavailable -> {
                if (outcome.severity != Severity.TRANSIENT) log.error("payout verification {} failed: {}", check.commandId, outcome.reason)
                if (check.alertedAt == null && Duration.between(check.createdAt, asOf) >= alertAfter) {
                    alert(check, AlertSeverity.WARNING, "the payout's debit SMS has waited $alertAfter for Verify.ET: ${outcome.reason}")
                    markAlerted(check)
                }
                update(
                    check,
                    nextCheck = asOf.plus(outcome.retryAfter ?: backoff(check.attempts)),
                    requestId = outcome.requestId ?: check.requestId,
                    error = outcome.reason,
                )
            }
        }
    }

    /** Money may leave twice: stop payouts and quarantine the device until operators have looked. */
    private fun contradiction(
        check: Check,
        reason: String,
    ) {
        val message = "Telebirr's receipt contradicts the debit SMS of payout ${check.intentId}: $reason"
        alerts.raise(
            DeviceGateway.KIND_CONTRADICTION,
            check.intentId.toString(),
            AlertSeverity.CRITICAL,
            message,
            mapOf("commandId" to check.commandId.toString(), "deviceId" to check.deviceId.toString()),
            ACTOR,
        )
        flags.makeSafe(SystemFlag.PAYOUTS_PAUSED, ACTOR, "payout verification: $reason")
        devices.quarantine(check.deviceId, "a debit SMS it reported is contradicted by Telebirr's receipt: $reason", ACTOR)
    }

    private fun alert(
        check: Check,
        severity: AlertSeverity,
        message: String,
    ) = alerts.raise(
        KIND_UNVERIFIED,
        check.commandId.toString(),
        severity,
        message,
        mapOf("intentId" to check.intentId.toString(), "transactionId" to check.transactionId),
        ACTOR,
    )

    private fun finish(
        check: Check,
        status: String,
        reason: String,
        evidence: ReferenceEvidence? = null,
    ): String {
        jdbc
            .sql(
                """
                UPDATE payout_verifications SET status = :status, decision_reason = :reason, evidence = CAST(:evidence AS jsonb),
                       version = version + 1
                WHERE command_id = :id
                """.trimIndent(),
            ).param("status", status)
            .param("reason", reason.take(MAX_TEXT))
            .param("evidence", evidence?.rawRedacted)
            .param("id", check.commandId)
            .update()
        audit.record(DeviceGateway.ENTITY, check.commandId.toString(), ACTOR, "VERIFICATION_$status", after = mapOf("reason" to reason))
        return status
    }

    private fun update(
        check: Check,
        nextCheck: Instant,
        attemptsDelta: Int = 0,
        requestId: String? = check.requestId,
        notFoundSince: Instant? = check.notFoundSince,
        clearRequest: Boolean = false,
        error: String? = null,
    ): String {
        jdbc
            .sql(
                """
                UPDATE payout_verifications SET next_check_at = :next, attempts = attempts + :delta, request_id = :requestId,
                       not_found_since = :notFoundSince, last_error = coalesce(:error, last_error), version = version + 1
                WHERE command_id = :id
                """.trimIndent(),
            ).param("next", Timestamp.from(nextCheck))
            .param("delta", attemptsDelta)
            .param("requestId", if (clearRequest) null else requestId)
            .param("notFoundSince", notFoundSince?.let(Timestamp::from))
            .param("error", error?.take(MAX_TEXT))
            .param("id", check.commandId)
            .update()
        return PENDING
    }

    private fun markAlerted(check: Check) {
        jdbc
            .sql("UPDATE payout_verifications SET alerted_at = now(), version = version + 1 WHERE command_id = :id")
            .param("id", check.commandId)
            .update()
    }

    private fun lock(commandId: UUID): Check? =
        jdbc
            .sql(
                """
                SELECT v.*, c.device_id, c.intent_id, c.amount, c.recipient, c.started_at
                FROM payout_verifications v JOIN device_commands c ON c.id = v.command_id
                WHERE v.command_id = :id
                FOR UPDATE OF v
                """.trimIndent(),
            ).param("id", commandId)
            .query { rs, _ -> rs.toCheck() }
            .optional()
            .orElse(null)

    private fun backoff(attempts: Int): Duration = Duration.ofSeconds(minOf(300L, 10L shl (attempts - 1).coerceIn(0, 5)))

    private fun ResultSet.toCheck() =
        Check(
            commandId = getObject("command_id", UUID::class.java),
            transactionId = getString("transaction_id"),
            requestId = getString("request_id"),
            attempts = getInt("attempts"),
            notFoundSince = getTimestamp("not_found_since")?.toInstant(),
            createdAt = getTimestamp("created_at").toInstant(),
            alertedAt = getTimestamp("alerted_at")?.toInstant(),
            version = getLong("version"),
            deviceId = getObject("device_id", UUID::class.java),
            intentId = getObject("intent_id", UUID::class.java),
            payout =
                LockedPayout(
                    Money.ofCentimes(getLong("amount")),
                    getString("recipient"),
                    getTimestamp("started_at").toInstant(),
                ),
        )

    companion object {
        const val PENDING = "PENDING"
        const val VERIFIED = "VERIFIED"
        const val MISMATCH = "MISMATCH"
        const val NOT_FOUND = "NOT_FOUND"
        const val ACTOR = "system:payout-verification"
        const val KIND_UNVERIFIED = "DEVICE_PAYOUT_UNVERIFIED"
        private const val TELEBIRR = "telebirr"
        private const val MAX_TEXT = 1000
        private val POLL = Duration.ofSeconds(10)
        private val log = LoggerFactory.getLogger(PayoutVerifications::class.java)
    }
}

@Component
@ConditionalOnProperty(prefix = "payments.payout-verification", name = ["enabled"], havingValue = "true", matchIfMissing = true)
class PayoutVerificationJob(
    private val verifications: PayoutVerifications,
) {
    @Scheduled(
        fixedDelayString = "\${payments.payout-verification.interval:PT5S}",
        initialDelayString = "\${payments.payout-verification.initial-delay:PT30S}",
    )
    fun run() {
        val run = verifications.processDue()
        if (run.verified + run.refused > 0) log.info("payout verifications: {} verified, {} not confirmed", run.verified, run.refused)
    }

    private companion object {
        val log = LoggerFactory.getLogger(PayoutVerificationJob::class.java)
    }
}
