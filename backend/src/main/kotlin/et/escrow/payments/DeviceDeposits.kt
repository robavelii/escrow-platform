package et.escrow.payments

import et.escrow.audit.AuditTrail
import et.escrow.escrow.EscrowService
import et.escrow.escrow.EscrowState
import et.escrow.ledger.JournalRequest
import et.escrow.ledger.LedgerService
import et.escrow.ledger.Posting
import et.escrow.ops.AlertSeverity
import et.escrow.ops.Alerts
import et.escrow.shared.Ids
import et.escrow.shared.Money
import et.escrow.shared.sum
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

/** What a buyer is told for the device path: send exactly [amount] to [walletMsisdn] from [fromMsisdn]. */
data class DeviceDepositInstructions(
    val escrowId: UUID,
    /** A few centimes less than the deposit, unique among the wallet's waiting escrows. The platform covers the rest. */
    val amount: Money,
    val deposit: Money,
    val walletMsisdn: String,
    val walletName: String?,
    /** Only a transfer from this number funds the escrow. */
    val fromMsisdn: String,
) {
    /** Redacted: holds phone numbers. */
    override fun toString() = "DeviceDepositInstructions($escrowId, $amount)"
}

class DeviceDepositUnavailableException(
    message: String,
) : PaymentException(message)

enum class CreditStatus(
    val decided: Boolean = true,
) {
    PENDING(decided = false),
    FUNDED,
    UNALLOCATED,
    UNCORROBORATED,
    DUPLICATE,
    UNREADABLE,
}

/** A credit SMS reported by a payment device, and what was decided about it. */
data class DeviceCredit(
    val inboxEventId: UUID,
    val source: String,
    val receivedAt: Instant,
    val status: CreditStatus,
    val transactionId: String?,
    val amount: Money?,
    val escrowId: UUID?,
    val reason: String?,
    val version: Long,
)

data class DeviceCreditRun(
    val funded: Int = 0,
    val unallocated: Int = 0,
    val uncorroborated: Int = 0,
    val other: Int = 0,
    val waiting: Int = 0,
) {
    val total: Int get() = funded + unallocated + uncorroborated + other + waiting

    operator fun plus(status: CreditStatus) =
        when (status) {
            CreditStatus.FUNDED -> copy(funded = funded + 1)
            CreditStatus.UNALLOCATED -> copy(unallocated = unallocated + 1)
            CreditStatus.UNCORROBORATED -> copy(uncorroborated = uncorroborated + 1)
            CreditStatus.PENDING -> copy(waiting = waiting + 1)
            else -> copy(other = other + 1)
        }
}

/**
 * The device deposit matcher (DEVICE_GATEWAY_PLAN §2).
 *
 * [instructions] gives a waiting escrow a unique amount: its deposit less 1..99 centimes, which no other unreleased
 * escrow on the wallet has and none released in the last [quarantine] had, so a late payment for an old escrow can
 * never fund a new one.
 *
 * Every credit SMS a device reports is queued ([register]) and decided by [processDue], one per transaction, under the
 * wallet's lock:
 *
 * 1. **Money first.** An SMS is a hint: anyone who can send an SMS as `127` can write one. It counts only when the
 *    same device's `*127#` balance checks just before and just after it show the balance rose by at least the sum of
 *    every credit SMS that device reported in between. A spoofed SMS adds to that sum but not to the balance, so it
 *    funds nothing, and it stops the genuine credits beside it from funding automatically too. Payouts in the window
 *    lower the delta, which can only send a genuine credit to an operator, never fund a false one. Windows are
 *    consecutive balance checks, so one rise can never confirm credits in two windows. Without both balance checks
 *    within [corroborationTimeout], the credit is UNCORROBORATED: nothing is recorded and an operator is alerted.
 * 2. **Recorded once.** The transaction is claimed in [TelebirrReceipts] before anything is posted; a transaction
 *    already recorded (another device, or deposit-by-reference) is a DUPLICATE.
 * 3. **Matched.** Confirmed money funds an escrow only when its amount is exactly an unreleased unique amount, the
 *    escrow is still waiting, the sender's number fits the buyer's and the transfer happened after the amount was
 *    given out. Otherwise it is posted to the wallet's unallocated receipts for an operator, and the escrow it was
 *    probably meant for (the unique amount's, or the only waiting one from that sender) goes to DEPOSIT_REVIEW.
 *
 * Confirmed but unallocated money whose transaction a buyer also submitted by reference is allocated by
 * [DepositClaims]: a verified reference plus this balance delta funds at any amount.
 */
@Service
class DeviceDeposits(
    private val jdbc: JdbcClient,
    private val ids: Ids,
    private val tx: TransactionTemplate,
    private val escrows: EscrowService,
    private val ledger: LedgerService,
    private val receipts: TelebirrReceipts,
    private val alerts: Alerts,
    private val audit: AuditTrail,
    @Value("\${payments.telebirr.wallet-id:}") walletId: String,
    @Value("\${payments.telebirr.wallet-msisdn:}") walletMsisdn: String,
    @Value("\${payments.telebirr.wallet-name:}") walletName: String,
    @param:Value("\${payments.device-deposits.corroboration-timeout:PT15M}") private val corroborationTimeout: Duration,
    @param:Value("\${payments.device-deposits.max-window:PT30M}") private val maxWindow: Duration,
    @param:Value("\${payments.device-deposits.recheck:PT20S}") private val recheck: Duration,
    @param:Value("\${payments.device-deposits.amount-quarantine:P7D}") private val quarantine: Duration,
) {
    /** The receiving wallet, from configuration; null when none is configured. */
    val wallet: ReceivingWallet? =
        if (walletId.isBlank() || walletMsisdn.isBlank()) null else ReceivingWallet(walletId, walletMsisdn, walletName.ifBlank { null })

    /** The unique amount for a waiting escrow, assigned on first request. The buyer's number comes from its refund destination. */
    @Transactional
    fun instructions(
        escrowId: UUID,
        asOf: Instant = Instant.now(),
    ): DeviceDepositInstructions {
        val wallet = wallet ?: throw DeviceDepositUnavailableException("no receiving wallet is configured")
        lockWallet(wallet)
        val escrow = escrows.lockForDecision(escrowId)
        if (escrow.state != EscrowState.AWAITING_DEPOSIT) throw DeviceDepositUnavailableException("the escrow is not waiting for a deposit")
        val buyer =
            TelebirrNumbers.fromDestination(escrow.refundDestination)
                ?: throw DeviceDepositUnavailableException(
                    "a deposit from the phone needs the buyer's Telebirr number as the refund destination; pay by transaction reference instead",
                )
        val deposit = escrow.settlement.deposit
        val existing = liveAmountFor(escrowId)
        val amount =
            existing?.amount ?: run {
                if (deposit.centimes <= MAX_OFFSET) throw DeviceDepositUnavailableException("the deposit is too small for a unique amount")
                releaseClosed(wallet)
                val taken =
                    jdbc
                        .sql(
                            """
                            SELECT amount FROM device_deposit_amounts
                            WHERE wallet = :wallet AND amount BETWEEN :low AND :high
                              AND (released_at IS NULL OR released_at > :since)
                            """.trimIndent(),
                        ).param("wallet", wallet.id)
                        .param("low", deposit.centimes - MAX_OFFSET)
                        .param("high", deposit.centimes - 1)
                        .param("since", Timestamp.from(asOf.minus(quarantine)))
                        .query(Long::class.java)
                        .set()
                val chosen =
                    (1..MAX_OFFSET).map { deposit.centimes - it }.filterNot { it in taken }.randomOrNull()
                        ?: throw DeviceDepositUnavailableException(
                            "too many waiting escrows have this deposit for a unique amount; pay by transaction reference instead",
                        )
                val id = ids.next()
                jdbc
                    .sql(
                        """
                        INSERT INTO device_deposit_amounts (id, escrow_id, wallet, deposit, amount, buyer_msisdn)
                        VALUES (:id, :escrow, :wallet, :deposit, :amount, :buyer)
                        """.trimIndent(),
                    ).param("id", id)
                    .param("escrow", escrowId)
                    .param("wallet", wallet.id)
                    .param("deposit", deposit.centimes)
                    .param("amount", chosen)
                    .param("buyer", buyer)
                    .update()
                audit.record(
                    ENTITY_AMOUNT,
                    id.toString(),
                    ACTOR,
                    "ASSIGNED",
                    after =
                        mapOf(
                            "escrowId" to escrowId.toString(),
                            "amount" to chosen,
                        ),
                )
                Money.ofCentimes(chosen)
            }
        return DeviceDepositInstructions(escrowId, amount, deposit, TelebirrNumbers.local(wallet.msisdn), wallet.name, buyer)
    }

    /** Queues a credit SMS stored in the inbox for [processDue]. Idempotent. */
    @Transactional
    fun register(inboxEventId: UUID) {
        jdbc
            .sql(
                """
                INSERT INTO device_credits (inbox_event_id, source, received_at)
                SELECT id, source, received_at FROM event_inbox
                WHERE id = :id AND event_type = :type AND starts_with(source, 'device:') AND signature_valid
                ON CONFLICT (inbox_event_id) DO NOTHING
                """.trimIndent(),
            ).param("id", inboxEventId)
            .param("type", CREDIT_EVENT)
            .update()
    }

    @Transactional(readOnly = true)
    fun find(inboxEventId: UUID): DeviceCredit? =
        jdbc
            .sql("SELECT * FROM device_credits WHERE inbox_event_id = :id")
            .param("id", inboxEventId)
            .query { rs, _ -> rs.toCredit() }
            .optional()
            .orElse(null)

    /** Decides due credits, each in its own transaction. Credits still waiting for a balance check are left for later. */
    fun processDue(
        asOf: Instant = Instant.now(),
        batchSize: Int = 50,
    ): DeviceCreditRun {
        var run = DeviceCreditRun()
        while (run.total < batchSize) {
            val status = tx.execute { decideNext(asOf) } ?: break
            run += status
        }
        return run
    }

    private fun decideNext(asOf: Instant): CreditStatus? {
        val credit =
            jdbc
                .sql(
                    """
                    SELECT * FROM device_credits
                    WHERE status = 'PENDING' AND next_check_at <= :asOf
                    ORDER BY next_check_at, received_at
                    LIMIT 1
                    FOR UPDATE SKIP LOCKED
                    """.trimIndent(),
                ).param("asOf", Timestamp.from(asOf))
                .query { rs, _ -> rs.toCredit() }
                .optional()
                .orElse(null) ?: return null
        val wallet = wallet ?: return wait(credit, asOf, "no receiving wallet is configured")
        lockWallet(wallet)
        val sms = sms(credit.inboxEventId)
        val parsed = sms?.let { TelebirrSmsParser.parse(it.sender, it.body) }
        val amount = parsed?.amount
        if (parsed == null || parsed.kind != TelebirrSmsKind.CREDIT || amount == null) {
            return finish(credit, CreditStatus.UNREADABLE, "not a Telebirr credit SMS")
        }
        val txn =
            parsed.transactionId ?: run {
                alerts.raise(
                    KIND_NO_TRANSACTION,
                    credit.inboxEventId.toString(),
                    AlertSeverity.WARNING,
                    "a credit SMS of ${amount.toPlainString()} ETB carries no transaction number; an operator must match it",
                    mapOf("source" to credit.source),
                    ACTOR,
                )
                return finish(credit, CreditStatus.UNREADABLE, "the SMS carries no transaction number", amount = amount)
            }
        if (receipts.exists(txn)) return finish(credit, CreditStatus.DUPLICATE, "the transaction is already recorded", txn, amount)

        val window =
            when (val check = corroborate(credit, wallet, asOf)) {
                is Corroboration.Waiting -> return wait(credit, asOf, check.reason)
                is Corroboration.Failed -> {
                    alerts.raise(
                        KIND_UNCORROBORATED,
                        credit.inboxEventId.toString(),
                        AlertSeverity.WARNING,
                        "credit SMS ${masked(txn)} for ${amount.toPlainString()} ETB is not confirmed by the balance: ${check.reason}. " +
                            "Check the wallet on the phone; if the money is there, an operator must record it",
                        mapOf("source" to credit.source, "transactionId" to masked(txn)),
                        ACTOR,
                    )
                    return finish(
                        credit,
                        CreditStatus.UNCORROBORATED,
                        check.reason,
                        txn,
                        amount,
                        before = check.before,
                        after = check.after,
                    )
                }
                is Corroboration.Confirmed -> check
            }

        val written = parsed.occurredAt?.toInstant()?.takeIf { plausible(it, credit.receivedAt) } ?: credit.receivedAt
        val target = liveAmount(wallet, amount)
        if (target != null) {
            val escrow = escrows.lockForDecision(target.escrowId)
            val problem =
                when {
                    escrow.state != EscrowState.AWAITING_DEPOSIT -> "the escrow is ${escrow.state}, not waiting for a deposit"
                    escrow.settlement.deposit.centimes != target.deposit -> "the escrow's deposit is not the one the amount was made for"
                    !TelebirrNumbers.matches(parsed.counterpartyPhone, target.buyerMsisdn) -> "the transfer is not from the buyer's number"
                    written < target.assignedAt.minus(CLOCK_SKEW) -> "the transfer happened before the unique amount was given out"
                    else -> null
                }
            if (problem == null) {
                if (!receipts.claim(txn, wallet.id, amount, ReceiptSource.DEVICE, escrow.id)) {
                    return finish(credit, CreditStatus.DUPLICATE, "the transaction is already recorded", txn, amount)
                }
                val sources =
                    buildList {
                        add(Posting.debit(receipts.cash(wallet.id), amount))
                        add(Posting.debit(receipts.matchingCost(wallet.id), escrow.settlement.deposit - amount))
                    }
                escrows.fundDeposit(escrow.id, sources, wallet.ledgerProvider, txn, ACTOR)
                jdbc
                    .sql("UPDATE device_deposit_amounts SET released_at = now(), release_reason = 'FUNDED' WHERE id = :id")
                    .param("id", target.id)
                    .update()
                return finish(
                    credit,
                    CreditStatus.FUNDED,
                    "the balance delta confirms the credit and its unique amount and sender match the escrow",
                    txn,
                    amount,
                    escrow.id,
                    window.before,
                    window.after,
                )
            }
            return unallocated(credit, wallet, txn, amount, problem, window, flag = target.escrowId)
        }
        // A wrong amount: if exactly one waiting escrow expects money from this sender, it was probably meant for it.
        val probable =
            liveAmounts(wallet).filter { TelebirrNumbers.matches(parsed.counterpartyPhone, it.buyerMsisdn) }.singleOrNull()?.escrowId
        return unallocated(credit, wallet, txn, amount, "no waiting escrow expects ${amount.toPlainString()} ETB", window, probable)
    }

    /** Records confirmed money no escrow can take, and puts the escrow it was probably meant for in front of an operator. */
    private fun unallocated(
        credit: DeviceCredit,
        wallet: ReceivingWallet,
        txn: String,
        amount: Money,
        reason: String,
        window: Corroboration.Confirmed,
        flag: UUID?,
    ): CreditStatus {
        // A buyer who also submitted this transaction by reference: the claim allocates it, the escrow stays as it is.
        val claimed = nudgeClaims(txn)
        // Lock the escrow before claiming the receipt: deposit-by-reference takes them in the same order.
        val escrow = flag?.takeUnless { claimed }?.let { escrows.lockForDecision(it) }
        if (!receipts.claim(txn, wallet.id, amount, ReceiptSource.DEVICE, null)) {
            return finish(credit, CreditStatus.DUPLICATE, "the transaction is already recorded", txn, amount)
        }
        ledger.post(
            JournalRequest(
                "telebirr:receipt:$txn",
                "UNALLOCATED_RECEIPT",
                listOf(Posting.debit(receipts.cash(wallet.id), amount), Posting.credit(receipts.unallocated(wallet.id), amount)),
                description = "credit ${masked(txn)} confirmed by the device balance, not matched to an escrow",
            ),
        )
        if (escrow != null && escrow.state == EscrowState.AWAITING_DEPOSIT) {
            escrows.flagDepositMismatch(escrow.id, ACTOR, "device credit ${masked(txn)}: $reason")
        }
        if (!claimed) {
            alerts.raise(
                KIND_UNALLOCATED,
                txn,
                AlertSeverity.WARNING,
                "${amount.toPlainString()} ETB arrived in the wallet (${masked(txn)}) but fits no escrow: $reason",
                mapOf("escrowId" to escrow?.id?.toString()),
                ACTOR,
            )
        }
        return finish(credit, CreditStatus.UNALLOCATED, reason, txn, amount, escrow?.id, window.before, window.after)
    }

    /** Brings forward any undecided deposit claim for [txn], skipping one being decided right now. True if there is one. */
    private fun nudgeClaims(txn: String): Boolean {
        val open =
            jdbc
                .sql(
                    """
                    SELECT count(*) FROM deposit_claims
                    WHERE provider = :provider AND reference = :txn AND status IN ('PENDING', 'VERIFYING')
                    """.trimIndent(),
                ).param("provider", DepositClaims.TELEBIRR)
                .param("txn", txn)
                .query(Long::class.java)
                .single()
        if (open == 0L) return false
        jdbc
            .sql(
                """
                UPDATE deposit_claims SET next_check_at = now(), version = version + 1
                WHERE id IN (SELECT id FROM deposit_claims
                             WHERE provider = :provider AND reference = :txn AND status IN ('PENDING', 'VERIFYING')
                             FOR UPDATE SKIP LOCKED)
                """.trimIndent(),
            ).param("provider", DepositClaims.TELEBIRR)
            .param("txn", txn)
            .update()
        return true
    }

    private sealed interface Corroboration {
        data class Waiting(
            val reason: String,
        ) : Corroboration

        data class Failed(
            val reason: String,
            val before: UUID? = null,
            val after: UUID? = null,
        ) : Corroboration

        data class Confirmed(
            val before: UUID,
            val after: UUID,
        ) : Corroboration
    }

    private data class Observation(
        val id: UUID,
        val balance: Money,
        val recordedAt: Instant,
    )

    /**
     * The reporting device's balance checks just before and just after the SMS reached us, and whether the balance rose
     * by at least what every credit SMS the device reported between them claims.
     */
    private fun corroborate(
        credit: DeviceCredit,
        wallet: ReceivingWallet,
        asOf: Instant,
    ): Corroboration {
        val after =
            observation(credit, wallet, "recorded_at > :at ORDER BY recorded_at, id", credit.receivedAt)
                ?: return if (Duration.between(credit.receivedAt, asOf) < corroborationTimeout) {
                    Corroboration.Waiting("waiting for the device's balance check after the SMS")
                } else {
                    Corroboration.Failed("the device reported no balance check within $corroborationTimeout of the SMS")
                }
        val before =
            observation(credit, wallet, "recorded_at < :at AND recorded_at >= :since ORDER BY recorded_at DESC, id DESC", credit.receivedAt)
                ?: return Corroboration.Failed("the device reported no balance check in the $maxWindow before the SMS", after = after.id)
        val claimed =
            jdbc
                .sql(
                    """
                    SELECT dedupe_key, payload ->> 'sender' AS sender, payload ->> 'body' AS body FROM event_inbox
                    WHERE source = :source AND event_type = :type AND signature_valid
                      AND received_at > :from AND received_at < :to
                    """.trimIndent(),
                ).param("source", credit.source)
                .param("type", CREDIT_EVENT)
                .param("from", Timestamp.from(before.recordedAt))
                .param("to", Timestamp.from(after.recordedAt))
                .query { rs, _ ->
                    val sms = TelebirrSmsParser.parse(rs.getString("sender"), rs.getString("body"))
                    (sms?.transactionId ?: rs.getString("dedupe_key")) to (sms?.amount ?: Money.ZERO)
                }.list()
                .toMap()
                .values
                .sum()
        val delta = after.balance - before.balance
        if (delta < claimed) {
            return Corroboration.Failed(
                "the balance rose by ${delta.toPlainString()} ETB between the balance checks around the SMS, " +
                    "less than the ${claimed.toPlainString()} ETB the credit SMS between them claim",
                before.id,
                after.id,
            )
        }
        return Corroboration.Confirmed(before.id, after.id)
    }

    private fun observation(
        credit: DeviceCredit,
        wallet: ReceivingWallet,
        condition: String,
        at: Instant,
    ): Observation? =
        jdbc
            .sql(
                """
                SELECT id, balance, recorded_at FROM wallet_balance_observations
                WHERE source = 'DEVICE_USSD' AND observed_by = :device AND wallet = :wallet AND $condition
                LIMIT 1
                """.trimIndent(),
            ).param("device", credit.source)
            .param("wallet", wallet.id)
            .param("at", Timestamp.from(at))
            .param("since", Timestamp.from(at.minus(maxWindow)))
            .query { rs, _ ->
                Observation(
                    rs.getObject("id", UUID::class.java),
                    Money.ofCentimes(rs.getLong("balance")),
                    rs.getTimestamp("recorded_at").toInstant(),
                )
            }.optional()
            .orElse(null)

    private class StoredSms(
        val sender: String,
        val body: String,
    ) {
        override fun toString() = "StoredSms"
    }

    private fun sms(inboxEventId: UUID): StoredSms? =
        jdbc
            .sql("SELECT payload ->> 'sender' AS sender, payload ->> 'body' AS body FROM event_inbox WHERE id = :id")
            .param("id", inboxEventId)
            .query { rs, _ -> StoredSms(rs.getString("sender") ?: "", rs.getString("body") ?: "") }
            .optional()
            .orElse(null)

    private class LiveAmount(
        val id: UUID,
        val escrowId: UUID,
        val deposit: Long,
        val amount: Money,
        val buyerMsisdn: String,
        val assignedAt: Instant,
    ) {
        override fun toString() = "LiveAmount($id, $escrowId)"
    }

    private fun liveAmount(
        wallet: ReceivingWallet,
        amount: Money,
    ): LiveAmount? =
        jdbc
            .sql("SELECT * FROM device_deposit_amounts WHERE wallet = :wallet AND amount = :amount AND released_at IS NULL")
            .param("wallet", wallet.id)
            .param("amount", amount.centimes)
            .query { rs, _ -> rs.toLiveAmount() }
            .optional()
            .orElse(null)

    private fun liveAmounts(wallet: ReceivingWallet): List<LiveAmount> =
        jdbc
            .sql(
                """
                SELECT d.* FROM device_deposit_amounts d JOIN escrows e ON e.id = d.escrow_id
                WHERE d.wallet = :wallet AND d.released_at IS NULL AND e.state = 'AWAITING_DEPOSIT'
                """.trimIndent(),
            ).param("wallet", wallet.id)
            .query { rs, _ -> rs.toLiveAmount() }
            .list()

    private fun liveAmountFor(escrowId: UUID): LiveAmount? =
        jdbc
            .sql("SELECT * FROM device_deposit_amounts WHERE escrow_id = :escrow AND released_at IS NULL")
            .param("escrow", escrowId)
            .query { rs, _ -> rs.toLiveAmount() }
            .optional()
            .orElse(null)

    /** Releases the amounts of escrows that stopped waiting some other way (funded by reference, expired, cancelled). */
    private fun releaseClosed(wallet: ReceivingWallet) {
        jdbc
            .sql(
                """
                UPDATE device_deposit_amounts d SET released_at = now(), release_reason = 'CLOSED'
                FROM escrows e
                WHERE e.id = d.escrow_id AND d.wallet = :wallet AND d.released_at IS NULL
                  AND e.state NOT IN ('AWAITING_DEPOSIT', 'DEPOSIT_REVIEW')
                """.trimIndent(),
            ).param("wallet", wallet.id)
            .update()
    }

    /** Serialises unique-amount assignment and credit decisions per wallet. */
    private fun lockWallet(wallet: ReceivingWallet) {
        jdbc
            .sql("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))")
            .param("key", "device-deposits:${wallet.id}")
            .query { _, _ -> }
            .list()
    }

    private fun wait(
        credit: DeviceCredit,
        asOf: Instant,
        reason: String,
    ): CreditStatus {
        jdbc
            .sql("UPDATE device_credits SET next_check_at = :next, version = version + 1 WHERE inbox_event_id = :id")
            .param("next", Timestamp.from(asOf.plus(recheck)))
            .param("id", credit.inboxEventId)
            .update()
        log.debug("device credit {} waiting: {}", credit.inboxEventId, reason)
        return CreditStatus.PENDING
    }

    private fun finish(
        credit: DeviceCredit,
        status: CreditStatus,
        reason: String,
        txn: String? = null,
        amount: Money? = null,
        escrowId: UUID? = null,
        before: UUID? = null,
        after: UUID? = null,
    ): CreditStatus {
        jdbc
            .sql(
                """
                UPDATE device_credits SET status = :status, decision_reason = :reason, transaction_id = :txn, amount = :amount,
                       escrow_id = :escrow, before_observation = :before, after_observation = :after, version = version + 1
                WHERE inbox_event_id = :id
                """.trimIndent(),
            ).param("status", status.name)
            .param("reason", reason.take(MAX_REASON))
            .param("txn", txn)
            .param("amount", amount?.centimes)
            .param("escrow", escrowId)
            .param("before", before)
            .param("after", after)
            .param("id", credit.inboxEventId)
            .update()
        audit.record(
            ENTITY_CREDIT,
            credit.inboxEventId.toString(),
            ACTOR,
            status.name,
            after =
                mapOf(
                    "transactionId" to txn?.let(::masked),
                    "amount" to amount?.toPlainString(),
                    "escrowId" to escrowId?.toString(),
                    "reason" to reason,
                ),
        )
        return status
    }

    /** The time in the body is within minutes of when we received the SMS: Telebirr's clock has been wrong by centuries. */
    private fun plausible(
        written: Instant,
        received: Instant,
    ) = !written.isAfter(received.plus(CLOCK_SKEW)) && !written.isBefore(received.minus(Duration.ofMinutes(30)))

    private fun masked(txn: String) = txn.take(3) + "*".repeat((txn.length - 5).coerceAtLeast(0)) + txn.takeLast(2)

    private fun ResultSet.toLiveAmount() =
        LiveAmount(
            getObject("id", UUID::class.java),
            getObject("escrow_id", UUID::class.java),
            getLong("deposit"),
            Money.ofCentimes(getLong("amount")),
            getString("buyer_msisdn"),
            getTimestamp("assigned_at").toInstant(),
        )

    private fun ResultSet.toCredit() =
        DeviceCredit(
            inboxEventId = getObject("inbox_event_id", UUID::class.java),
            source = getString("source"),
            receivedAt = getTimestamp("received_at").toInstant(),
            status = CreditStatus.valueOf(getString("status")),
            transactionId = getString("transaction_id"),
            amount = getLong("amount").let { if (wasNull()) null else Money.ofCentimes(it) },
            escrowId = getObject("escrow_id", UUID::class.java),
            reason = getString("decision_reason"),
            version = getLong("version"),
        )

    companion object {
        const val CREDIT_EVENT = "telebirr.sms.credit"
        const val ACTOR = "system:device-deposits"
        const val ENTITY_AMOUNT = "device_deposit_amount"
        const val ENTITY_CREDIT = "device_credit"
        const val KIND_UNCORROBORATED = "DEPOSIT_UNCORROBORATED"
        const val KIND_UNALLOCATED = "UNALLOCATED_RECEIPT"
        const val KIND_NO_TRANSACTION = "CREDIT_WITHOUT_TRANSACTION"

        /** A unique amount is the deposit less 1..[MAX_OFFSET] centimes. */
        const val MAX_OFFSET = 99L
        private const val MAX_REASON = 1000
        private val CLOCK_SKEW: Duration = Duration.ofMinutes(5)
        private val log = LoggerFactory.getLogger(DeviceDeposits::class.java)
    }
}

/** Queues each credit SMS from the inbox for the matcher. */
@Component
class DeviceCreditInbox(
    private val deposits: DeviceDeposits,
) : InboxHandler {
    override val eventTypes = setOf(DeviceDeposits.CREDIT_EVENT)

    override fun handle(event: InboxEvent) = deposits.register(event.id)
}

@Component
@ConditionalOnProperty(prefix = "payments.device-deposits", name = ["enabled"], havingValue = "true", matchIfMissing = true)
class DeviceDepositJob(
    private val deposits: DeviceDeposits,
) {
    @Scheduled(
        fixedDelayString = "\${payments.device-deposits.interval:PT5S}",
        initialDelayString = "\${payments.device-deposits.initial-delay:PT30S}",
    )
    fun run() {
        val run = deposits.processDue()
        if (run.funded + run.unallocated + run.uncorroborated > 0) {
            log.info(
                "device credits: {} funded, {} unallocated, {} not confirmed by the balance",
                run.funded,
                run.unallocated,
                run.uncorroborated,
            )
        }
    }

    private companion object {
        val log = LoggerFactory.getLogger(DeviceDepositJob::class.java)
    }
}
