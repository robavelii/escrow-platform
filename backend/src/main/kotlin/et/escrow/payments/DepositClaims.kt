package et.escrow.payments

import et.escrow.audit.AuditTrail
import et.escrow.escrow.EscrowService
import et.escrow.escrow.EscrowState
import et.escrow.ledger.Posting
import et.escrow.ops.Limit
import et.escrow.ops.Limits
import et.escrow.ops.SystemFlag
import et.escrow.ops.SystemFlags
import et.escrow.shared.Ids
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

/** Our receiving Telebirr wallet. From configuration only: it is a real phone number and never committed. */
data class ReceivingWallet(
    /** Short stable name used in the ledger account, e.g. `main` → `asset:provider:telebirr:main`. */
    val id: String,
    val msisdn: String,
    /** The account holder's name as Telebirr shows it, if known. */
    val name: String?,
) {
    init {
        require(Regex("^[a-z0-9][a-z0-9_-]*$").matches(id)) { "invalid wallet id" }
        require(Regex("^\\d{9,15}$").matches(msisdn)) { "the wallet number must be 9..15 digits" }
    }

    val ledgerProvider: String get() = "telebirr:$id"

    override fun toString() = "ReceivingWallet($id)"
}

enum class ClaimStatus(
    val decided: Boolean = false,
) {
    PENDING,
    VERIFYING,
    ACCEPTED(decided = true),
    REJECTED(decided = true),
    REVIEW(decided = true),
}

data class DepositClaim(
    val id: UUID,
    val escrowId: UUID,
    val provider: String,
    val reference: String,
    val submittedBy: String,
    val submittedAt: Instant,
    val status: ClaimStatus,
    val verifyRequestId: String?,
    val notFoundAt: Instant?,
    val attempts: Int,
    val decision: String?,
    val decisionReason: String?,
    val version: Long,
) {
    fun toRequest() = VerificationRequest(id, provider, reference)
}

/** What happened to a submission. [claimId] is null when it was refused before a claim was stored. */
data class ClaimReceipt(
    val claimId: UUID?,
    val status: ClaimStatus,
    val decision: String? = null,
)

class InvalidReferenceException : PaymentException("no transaction reference found; paste the number from the payment SMS")

/** Finds the provider's transaction reference in whatever the payer pasted: the number, a receipt link or the SMS. */
object TransactionReference {
    private val WHOLE = Regex("^[A-Za-z0-9]{6,40}$")
    private val TELEBIRR = Regex("(?<![A-Z0-9])[A-Z0-9]{10}(?![A-Z0-9])")

    /**
     * The one reference in [input], upper-cased, or null when there is none or more than one. A Telebirr reference is
     * ten letters and digits with at least one of each, so phone numbers and amounts in an SMS are never mistaken for it.
     */
    fun extract(input: String): String? {
        val trimmed = input.trim()
        if (WHOLE.matches(trimmed)) return trimmed.uppercase()
        val candidates =
            TELEBIRR
                .findAll(trimmed.uppercase())
                .map { it.value }
                .filter { token -> token.any(Char::isLetter) && token.any(Char::isDigit) }
                .toSet()
        return candidates.singleOrNull()
    }
}

/** The decision for a verified receipt. */
sealed interface MatchDecision {
    data object Fund : MatchDecision

    data class Reject(
        val code: String,
        val reason: String,
    ) : MatchDecision

    data class Review(
        val code: String,
        val reason: String,
    ) : MatchDecision

    /** Not yet: the device may still confirm the money with a balance delta. Decide again later. */
    data class Wait(
        val reason: String,
    ) : MatchDecision
}

data class MatchContext(
    val escrowState: EscrowState,
    val deposit: Money,
    /** When the escrow entered AWAITING_DEPOSIT; null if it never did. */
    val awaitingSince: Instant?,
    val wallet: ReceivingWallet?,
    val verifyOnlyCap: Money,
    val now: Instant,
    /** Reconciliation found the wallet short (or could not check it): a verified reference alone must not fund. */
    val verifyOnlyPaused: Boolean = false,
    /** The same transaction as the ledger already records it, if it does: the device saw the money arrive. */
    val recorded: RecordedReceipt? = null,
    /** A reference that needs more than verification should wait for the device's balance delta rather than go to review. */
    val awaitingCorroboration: Boolean = false,
)

/**
 * The funding checks of VERIFY_ET_PLAN §4, as a pure function of the evidence and the escrow (locked by the caller).
 * Only a receipt that passes every check funds an escrow; failures that prove the receipt is not for this escrow are
 * REJECTED, and anything a human should look at goes to REVIEW. The uniqueness of the reference (check 5) is enforced
 * by the database before a claim exists, and a receipt the ledger already holds for an escrow is rejected. Check 7
 * (sender name resembles the buyer) needs real identities (roadmap 4.1) and is not applied yet.
 *
 * A receipt the device has already confirmed with a balance delta ([MatchContext.recorded], unallocated) funds at any
 * amount and despite a verify-only pause: the money is known to be in the wallet. Otherwise, above the cap or while
 * paused, the claim waits for that confirmation while [MatchContext.awaitingCorroboration], then goes to review.
 */
object DepositMatcher {
    val CLOCK_SKEW: Duration = Duration.ofMinutes(5)

    fun decide(
        evidence: ReferenceEvidence,
        context: MatchContext,
    ): MatchDecision {
        // 1. The right rail.
        if (evidence.provider != "telebirr") return MatchDecision.Reject("wrong_provider", "receipt is not a Telebirr receipt")
        val wallet = context.wallet ?: return MatchDecision.Review("wallet_not_configured", "the receiving wallet is not configured")

        // 4. Fresh: not older than the escrow's wait for a deposit, and not from the future.
        val since = context.awaitingSince
        if (since != null && evidence.transactionTime < since.minus(CLOCK_SKEW)) {
            return MatchDecision.Reject("stale_receipt", "the transfer happened before the escrow was waiting for a deposit")
        }
        if (evidence.transactionTime >
            context.now.plus(CLOCK_SKEW)
        ) {
            return MatchDecision.Reject("future_receipt", "the receipt is dated in the future")
        }

        // 2. Paid to our wallet.
        evidence.settlementMatch?.let { match ->
            if (!match.matched) return MatchDecision.Reject("wrong_receiver", "the verifier did not match the receiver to our wallet")
            if (match.ambiguous) return MatchDecision.Review("receiver_ambiguous", "the receiver matched more than one account")
        }
        when (receiverMatches(evidence.receiverAccount, wallet.msisdn)) {
            false -> return MatchDecision.Reject("wrong_receiver", "the transfer went to another account")
            null ->
                if (evidence.settlementMatch ==
                    null
                ) {
                    return MatchDecision.Review("receiver_unconfirmed", "the receiver could not be confirmed")
                }
            true -> Unit
        }
        if (wallet.name != null && evidence.receiverName != null && !sameName(wallet.name, evidence.receiverName)) {
            return MatchDecision.Reject("wrong_receiver_name", "the receiver's name is not our wallet's")
        }
        // 5. Not recorded for an escrow already, by either path.
        val recorded = context.recorded
        if (recorded?.allocation == ReceiptAllocation.ESCROW) {
            return MatchDecision.Reject("already_recorded", "the receipt has already funded an escrow")
        }
        if (recorded?.allocation == ReceiptAllocation.RETURN) {
            return MatchDecision.Reject("returned", "the money was returned to its payer")
        }

        // 6. The escrow still waits for this deposit (not funded already, not expired).
        if (context.escrowState != EscrowState.AWAITING_DEPOSIT) {
            return MatchDecision.Review("escrow_not_awaiting", "the escrow is ${context.escrowState}, not waiting for a deposit")
        }
        // 3. Exactly the amount.
        if (evidence.amount != context.deposit) {
            return MatchDecision.Review("amount_mismatch", "received ${evidence.amount}, expected ${context.deposit}")
        }
        // 5. Never confirmed by anyone before.
        if (evidence.firstConfirmation != true) return MatchDecision.Review("confirmed_elsewhere", "the receipt was confirmed before")
        // Corroboration policy: a verified reference plus the device's balance delta funds at any amount.
        if (recorded != null) {
            if (recorded.amount != evidence.amount) {
                return MatchDecision.Review("recorded_amount_differs", "the device recorded ${recorded.amount} for this receipt")
            }
            return MatchDecision.Fund
        }
        // While reconciliation has verify-only funding paused, or above the cap, a verified reference alone is not enough.
        if (context.verifyOnlyPaused) {
            if (context.awaitingCorroboration) {
                return MatchDecision.Wait(
                    "verify-only funding is paused; waiting for the device's balance delta",
                )
            }
            return MatchDecision.Review(
                "verify_only_paused",
                "verify-only funding is paused by wallet reconciliation; an operator must confirm the wallet balance",
            )
        }
        if (evidence.amount > context.verifyOnlyCap) {
            if (context.awaitingCorroboration) {
                return MatchDecision.Wait(
                    "above the verify-only cap; waiting for the device's balance delta",
                )
            }
            return MatchDecision.Review(
                "above_verify_only_cap",
                "deposits above ${context.verifyOnlyCap} need an operator to confirm the wallet balance",
            )
        }
        return MatchDecision.Fund
    }

    /**
     * Whether a receiver number as shown (possibly masked with `*`) is [msisdn]. True or false when there are enough
     * visible digits to tell, null when there are not. Local `09…`/`07…` numbers are compared in international form.
     */
    fun receiverMatches(
        shown: String?,
        msisdn: String,
    ): Boolean? {
        val receiver = shown?.filter { it.isDigit() || it == '*' }?.let(::international) ?: return null
        val wallet = international(msisdn)
        if (receiver.length != wallet.length) return if (receiver.none { it == '*' }) false else null
        val visible = receiver.indices.filter { receiver[it] != '*' }
        if (visible.size < MIN_VISIBLE_DIGITS) return null
        return visible.all { receiver[it] == wallet[it] }
    }

    private fun international(number: String) = if (number.length == 10 && number.startsWith("0")) "251" + number.drop(1) else number

    private fun sameName(
        a: String,
        b: String,
    ) = normal(a) == normal(b)

    private fun normal(name: String) =
        name
            .trim()
            .lowercase()
            .split(Regex("\\s+"))
            .joinToString(" ")

    private const val MIN_VISIBLE_DIGITS = 6
}

data class ClaimRun(
    val accepted: Int = 0,
    val rejected: Int = 0,
    val review: Int = 0,
    val waiting: Int = 0,
) {
    val total: Int get() = accepted + rejected + review + waiting
}

/**
 * Deposit-by-reference (VERIFY_ET_PLAN §4).
 *
 * [submit] stores a claim for a reference; the database lets each (provider, reference) be claimed once, ever.
 * [processDue] works through claims: it leases one (SKIP LOCKED), calls the [ReferenceVerifier] outside any transaction,
 * then decides in one transaction with the escrow locked. A verified receipt goes through [DepositMatcher] and either
 * funds the escrow, is rejected, or goes to review (moving a waiting escrow to DEPOSIT_REVIEW). A reference the verifier
 * cannot find is re-checked once before it is rejected. Errors only delay; a claim unresolved after [unresolvedAfter]
 * goes to review.
 */
@Service
class DepositClaims(
    private val jdbc: JdbcClient,
    private val ids: Ids,
    private val tx: TransactionTemplate,
    private val escrows: EscrowService,
    private val limits: Limits,
    private val flags: SystemFlags,
    private val audit: AuditTrail,
    private val verifiers: List<ReferenceVerifier>,
    private val receipts: TelebirrReceipts,
    @Value("\${payments.telebirr.wallet-id:}") walletId: String,
    @Value("\${payments.telebirr.wallet-msisdn:}") walletMsisdn: String,
    @Value("\${payments.telebirr.wallet-name:}") walletName: String,
    @param:Value("\${payments.deposit-claims.unresolved-after:PT30M}") private val unresolvedAfter: Duration,
    @param:Value("\${payments.deposit-claims.not-found-recheck:PT2M}") private val notFoundRecheck: Duration,
    @param:Value("\${payments.deposit-claims.lease:PT2M}") private val lease: Duration,
    @param:Value("\${payments.deposit-claims.corroboration-wait:PT10M}") private val corroborationWait: Duration,
) {
    private val wallet: ReceivingWallet? =
        if (walletId.isBlank() || walletMsisdn.isBlank()) null else ReceivingWallet(walletId, walletMsisdn, walletName.ifBlank { null })

    /** Stores a claim for the reference found in [input]. Only the reference is kept: the pasted SMS holds the payer's balance. */
    @Transactional
    fun submit(
        escrowId: UUID,
        input: String,
        submittedBy: String,
        provider: String = TELEBIRR,
    ): ClaimReceipt {
        val reference = TransactionReference.extract(input) ?: throw InvalidReferenceException()
        escrows.find(escrowId)
        val id = ids.next()
        val inserted =
            jdbc
                .sql(
                    """
                    INSERT INTO deposit_claims (id, escrow_id, provider, reference, submitted_by, status)
                    VALUES (:id, :escrow, :provider, :reference, :by, 'PENDING')
                    ON CONFLICT (provider, reference) DO NOTHING
                    """.trimIndent(),
                ).param("id", id)
                .param("escrow", escrowId)
                .param("provider", provider)
                .param("reference", reference)
                .param("by", submittedBy)
                .update()
        if (inserted == 0) {
            val existing =
                jdbc
                    .sql("SELECT id FROM deposit_claims WHERE provider = :provider AND reference = :reference")
                    .param("provider", provider)
                    .param("reference", reference)
                    .query(UUID::class.java)
                    .single()
            audit.record(ENTITY, existing.toString(), submittedBy, "DUPLICATE_SUBMISSION", after = mapOf("escrowId" to escrowId.toString()))
            return ClaimReceipt(null, ClaimStatus.REJECTED, "reference_already_claimed")
        }
        audit.record(
            ENTITY,
            id.toString(),
            submittedBy,
            "SUBMITTED",
            after =
                mapOf(
                    "escrowId" to escrowId.toString(),
                    "reference" to masked(reference),
                ),
        )
        return ClaimReceipt(id, ClaimStatus.PENDING)
    }

    @Transactional(readOnly = true)
    fun find(id: UUID): DepositClaim =
        jdbc
            .sql("SELECT * FROM deposit_claims WHERE id = :id")
            .param("id", id)
            .query { rs, _ -> rs.toClaim() }
            .single()

    @Transactional(readOnly = true)
    fun forEscrow(escrowId: UUID): List<DepositClaim> =
        jdbc
            .sql("SELECT * FROM deposit_claims WHERE escrow_id = :escrow ORDER BY submitted_at, id")
            .param("escrow", escrowId)
            .query { rs, _ -> rs.toClaim() }
            .list()

    fun processDue(
        asOf: Instant = Instant.now(),
        batchSize: Int = 50,
    ): ClaimRun {
        var run = ClaimRun()
        while (run.total < batchSize) {
            val claim = tx.execute { leaseNext(asOf) } ?: break
            val outcome = consult(claim)
            val status = tx.execute { decide(claim, outcome, asOf) }
            run =
                when (status) {
                    ClaimStatus.ACCEPTED -> run.copy(accepted = run.accepted + 1)
                    ClaimStatus.REJECTED -> run.copy(rejected = run.rejected + 1)
                    ClaimStatus.REVIEW -> run.copy(review = run.review + 1)
                    else -> run.copy(waiting = run.waiting + 1)
                }
        }
        return run
    }

    /** The verifier call, outside any transaction. Never throws: a failure is an [VerificationOutcome.Unavailable]. */
    private fun consult(claim: DepositClaim): VerificationOutcome {
        val verifier =
            verifiers.firstOrNull { it.supports(claim.provider) }
                ?: return VerificationOutcome.Unavailable("no verifier for ${claim.provider}", Severity.TRANSIENT)
        return try {
            val requestId = claim.verifyRequestId
            if (requestId != null) verifier.poll(claim.toRequest(), requestId) else verifier.verify(claim.toRequest())
        } catch (e: Exception) {
            VerificationOutcome.Unavailable(
                "verifier failed: ${e.javaClass.simpleName}",
                Severity.TRANSIENT,
                requestId = claim.verifyRequestId,
            )
        }
    }

    /** Claims the next due claim for [lease], so no other processor takes it while the verifier is consulted. */
    private fun leaseNext(asOf: Instant): DepositClaim? {
        val due =
            jdbc
                .sql(
                    """
                    SELECT * FROM deposit_claims
                    WHERE status IN ('PENDING', 'VERIFYING') AND next_check_at <= :asOf
                    ORDER BY next_check_at
                    LIMIT 1
                    FOR UPDATE SKIP LOCKED
                    """.trimIndent(),
                ).param("asOf", Timestamp.from(asOf))
                .query { rs, _ -> rs.toClaim() }
                .optional()
                .orElse(null) ?: return null
        update(due, due.status, nextCheck = asOf.plus(lease), attemptsDelta = 1)
        return find(due.id)
    }

    private fun decide(
        leased: DepositClaim,
        outcome: VerificationOutcome,
        asOf: Instant,
    ): ClaimStatus {
        val claim = lockClaim(leased.id)
        if (claim.version != leased.version) return claim.status // another processor took over after the lease ran out
        val overdue = Duration.between(claim.submittedAt, asOf) >= unresolvedAfter
        return when (outcome) {
            is VerificationOutcome.Verified -> match(claim, outcome.evidence, asOf)
            is VerificationOutcome.NotVerified ->
                if (claim.notFoundAt == null && !overdue) {
                    update(
                        claim,
                        ClaimStatus.PENDING,
                        nextCheck = asOf.plus(notFoundRecheck),
                        notFoundAt = asOf,
                        clearRequest = true,
                        error = outcome.reason,
                    )
                } else {
                    finish(claim, ClaimStatus.REJECTED, "not_verified", outcome.reason)
                }
            is VerificationOutcome.Queued ->
                if (overdue) {
                    review(claim, "unresolved", "not verified within $unresolvedAfter")
                } else {
                    update(claim, ClaimStatus.VERIFYING, nextCheck = asOf.plus(outcome.pollAfter ?: POLL), requestId = outcome.requestId)
                }
            is VerificationOutcome.Unavailable -> {
                if (outcome.severity != Severity.TRANSIENT) log.error("deposit claim {} not verified: {}", claim.id, outcome.reason)
                if (overdue) {
                    review(claim, "unresolved", "not verified within $unresolvedAfter: ${outcome.reason}")
                } else {
                    val requestId = outcome.requestId ?: claim.verifyRequestId
                    val status = if (requestId != null) ClaimStatus.VERIFYING else ClaimStatus.PENDING
                    update(
                        claim,
                        status,
                        nextCheck = asOf.plus(outcome.retryAfter ?: backoff(claim.attempts)),
                        requestId = requestId,
                        error = outcome.reason,
                    )
                }
            }
        }
    }

    private fun match(
        claim: DepositClaim,
        evidence: ReferenceEvidence,
        asOf: Instant,
    ): ClaimStatus {
        val escrow = escrows.lockForDecision(claim.escrowId)
        // After the escrow lock, like the device path, so the two never wait on each other in opposite orders.
        val recorded = receipts.lock(claim.reference)
        val context =
            MatchContext(
                escrowState = escrow.state,
                deposit = escrow.settlement.deposit,
                awaitingSince = escrows.awaitingDepositSince(escrow.id),
                wallet = wallet,
                verifyOnlyCap = limits.get(Limit.VERIFY_ONLY_CAP),
                now = asOf,
                // Under a SHARE lock: a pause committed before this decision is seen, one in progress waits for it.
                verifyOnlyPaused = flags.lockedValue(SystemFlag.VERIFY_ONLY_FUNDING_PAUSED),
                recorded = recorded,
                awaitingCorroboration = Duration.between(claim.submittedAt, asOf) < corroborationWait,
            )
        return when (val decision = DepositMatcher.decide(evidence, context)) {
            MatchDecision.Fund -> fund(claim, escrow.id, evidence, recorded, asOf)
            is MatchDecision.Reject -> finish(claim, ClaimStatus.REJECTED, decision.code, decision.reason, evidence)
            is MatchDecision.Review -> review(claim, decision.code, decision.reason, evidence)
            is MatchDecision.Wait ->
                update(
                    claim,
                    ClaimStatus.PENDING,
                    nextCheck = maxOf(asOf.plus(POLL), claim.submittedAt.plus(corroborationWait)),
                    clearRequest = true,
                    error = decision.reason,
                )
        }
    }

    /**
     * Funds the escrow: from the wallet's cash when the receipt is new to the ledger (claimed first, so the device path
     * cannot record it as well), or by allocating the unallocated receipt the device already recorded.
     */
    private fun fund(
        claim: DepositClaim,
        escrowId: UUID,
        evidence: ReferenceEvidence,
        recorded: RecordedReceipt?,
        asOf: Instant,
    ): ClaimStatus {
        val wallet = wallet!!
        if (recorded == null) {
            if (!receipts.claim(claim.reference, wallet.id, evidence.amount, ReceiptSource.REFERENCE, escrowId)) {
                // The device recorded it a moment ago: decide again on what it recorded.
                return update(claim, claim.status, nextCheck = asOf.plus(POLL), error = "the receipt was recorded meanwhile")
            }
            escrows.confirmDeposit(escrowId, wallet.ledgerProvider, claim.reference, evidence.amount, ACTOR)
            return finish(claim, ClaimStatus.ACCEPTED, "funded", "verified receipt passed every check", evidence)
        }
        check(receipts.allocate(claim.reference, escrowId)) { "receipt for claim ${claim.id} is not unallocated" }
        escrows.fundDeposit(
            escrowId,
            listOf(Posting.debit(receipts.unallocated(recorded.wallet), evidence.amount)),
            wallet.ledgerProvider,
            claim.reference,
            ACTOR,
        )
        return finish(
            claim,
            ClaimStatus.ACCEPTED,
            "funded_corroborated",
            "verified receipt, confirmed by the device's balance delta",
            evidence,
        )
    }

    /** REVIEW the claim and, when the escrow is still waiting, move it to DEPOSIT_REVIEW so an operator sees it. */
    private fun review(
        claim: DepositClaim,
        code: String,
        reason: String,
        evidence: ReferenceEvidence? = null,
    ): ClaimStatus {
        val escrow = escrows.lockForDecision(claim.escrowId)
        if (escrow.state == EscrowState.AWAITING_DEPOSIT) escrows.flagDepositMismatch(escrow.id, ACTOR, "deposit claim ${claim.id}: $code")
        return finish(claim, ClaimStatus.REVIEW, code, reason, evidence)
    }

    private fun finish(
        claim: DepositClaim,
        status: ClaimStatus,
        code: String,
        reason: String,
        evidence: ReferenceEvidence? = null,
    ): ClaimStatus {
        jdbc
            .sql(
                """
                UPDATE deposit_claims SET status = :status, decision = :code, decision_reason = :reason,
                       evidence = CAST(:evidence AS jsonb), version = version + 1
                WHERE id = :id
                """.trimIndent(),
            ).param("status", status.name)
            .param("code", code)
            .param("reason", reason)
            .param("evidence", evidence?.rawRedacted)
            .param("id", claim.id)
            .update()
        audit.record(ENTITY, claim.id.toString(), ACTOR, status.name, after = mapOf("decision" to code, "reason" to reason))
        return status
    }

    private fun update(
        claim: DepositClaim,
        status: ClaimStatus,
        nextCheck: Instant,
        attemptsDelta: Int = 0,
        requestId: String? = claim.verifyRequestId,
        notFoundAt: Instant? = claim.notFoundAt,
        clearRequest: Boolean = false,
        error: String? = null,
    ): ClaimStatus {
        jdbc
            .sql(
                """
                UPDATE deposit_claims SET status = :status, next_check_at = :next, attempts = attempts + :delta,
                       verify_request_id = :requestId, not_found_at = :notFoundAt, last_error = coalesce(:error, last_error),
                       version = version + 1
                WHERE id = :id
                """.trimIndent(),
            ).param("status", status.name)
            .param("next", Timestamp.from(nextCheck))
            .param("delta", attemptsDelta)
            .param("requestId", if (clearRequest) null else requestId)
            .param("notFoundAt", notFoundAt?.let(Timestamp::from))
            .param("error", error?.take(MAX_ERROR))
            .param("id", claim.id)
            .update()
        return status
    }

    private fun lockClaim(id: UUID): DepositClaim =
        jdbc
            .sql("SELECT * FROM deposit_claims WHERE id = :id FOR UPDATE")
            .param("id", id)
            .query { rs, _ -> rs.toClaim() }
            .single()

    private fun backoff(attempts: Int): Duration = Duration.ofSeconds(minOf(300L, 10L shl (attempts - 1).coerceIn(0, 5)))

    /** References appear in support conversations; log and audit only the masked form. */
    private fun masked(reference: String) = reference.take(3) + "*".repeat((reference.length - 5).coerceAtLeast(0)) + reference.takeLast(2)

    private fun ResultSet.toClaim() =
        DepositClaim(
            id = getObject("id", UUID::class.java),
            escrowId = getObject("escrow_id", UUID::class.java),
            provider = getString("provider"),
            reference = getString("reference"),
            submittedBy = getString("submitted_by"),
            submittedAt = getTimestamp("submitted_at").toInstant(),
            status = ClaimStatus.valueOf(getString("status")),
            verifyRequestId = getString("verify_request_id"),
            notFoundAt = getTimestamp("not_found_at")?.toInstant(),
            attempts = getInt("attempts"),
            decision = getString("decision"),
            decisionReason = getString("decision_reason"),
            version = getLong("version"),
        )

    companion object {
        const val ENTITY = "deposit_claim"
        const val ACTOR = "system:deposit-claims"
        const val TELEBIRR = "telebirr"
        private const val MAX_ERROR = 1000
        private val POLL = Duration.ofSeconds(10)
        private val log = LoggerFactory.getLogger(DepositClaims::class.java)
    }
}

@Component
@ConditionalOnProperty(prefix = "payments.deposit-claims", name = ["enabled"], havingValue = "true", matchIfMissing = true)
class DepositClaimJob(
    private val claims: DepositClaims,
) {
    @Scheduled(
        fixedDelayString = "\${payments.deposit-claims.interval:PT5S}",
        initialDelayString = "\${payments.deposit-claims.initial-delay:PT30S}",
    )
    fun run() {
        val run = claims.processDue()
        if (run.accepted + run.rejected + run.review > 0) {
            log.info("deposit claims: {} accepted, {} rejected, {} to review", run.accepted, run.rejected, run.review)
        }
    }

    private companion object {
        val log = LoggerFactory.getLogger(DepositClaimJob::class.java)
    }
}
