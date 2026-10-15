package et.escrow.devices

import et.escrow.audit.AuditTrail
import et.escrow.ledger.AccountCode
import et.escrow.ledger.AccountType
import et.escrow.ledger.BalanceStrategy
import et.escrow.ledger.JournalRequest
import et.escrow.ledger.LedgerService
import et.escrow.ledger.Posting
import et.escrow.ops.AlertSeverity
import et.escrow.ops.Alerts
import et.escrow.ops.Approval
import et.escrow.ops.ApprovalHandler
import et.escrow.ops.SystemFlag
import et.escrow.ops.SystemFlags
import et.escrow.payments.IntentStatus
import et.escrow.payments.Observation
import et.escrow.payments.PaymentProvider
import et.escrow.payments.PayoutRequest
import et.escrow.payments.PayoutSettled
import et.escrow.payments.PayoutSettlement
import et.escrow.payments.ProviderCapabilities
import et.escrow.payments.ProviderException
import et.escrow.payments.ProviderOperation
import et.escrow.payments.ProviderResult
import et.escrow.payments.ProviderStatus
import et.escrow.payments.ReferenceVerifier
import et.escrow.payments.TelebirrNumbers
import et.escrow.payments.TelebirrSmsKind
import et.escrow.payments.TelebirrSmsParser
import et.escrow.shared.Ids
import et.escrow.shared.Money
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.event.TransactionPhase
import org.springframework.transaction.event.TransactionalEventListener
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.json.JsonMapper
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** What a device says about a command it was given (DEVICE_API.md, `POST /commands/{id}/ack`). */
enum class CommandAck { VERIFIED, STARTED, USSD_DONE }

/** How a device says a command ended (DEVICE_API.md, `POST /commands/{id}/result`). */
enum class CommandResultStatus { SUCCEEDED, FAILED, UNKNOWN, REJECTED }

/** A signed command, as handed to its device. */
class IssuedCommand(
    val id: UUID,
    val command: ByteArray,
    val signature: ByteArray,
)

sealed interface CommandReply {
    data object Accepted : CommandReply

    /** No such command for this device. */
    data object NotFound : CommandReply

    data class Refused(
        val reason: String,
    ) : CommandReply
}

/**
 * The device gateway (DEVICE_GATEWAY_PLAN §3 and §5): pays out from a Telebirr wallet through the phone that holds it.
 * A payout becomes one signed command for the wallet's assigned device, which collects it by long poll, acknowledges
 * each step and reports a result. What the backend concludes from that:
 *
 * - **Never dialled** (FAILED, safe to retry): the device never acknowledged STARTED. The app dials only once the
 *   backend has accepted STARTED, which it does only before the command expires; a command that was not collected in
 *   time, or not started by its expiry, is given up as EXPIRED and can then never start (the database enforces this).
 * - **Paid** (SUCCEEDED): a debit SMS, re-parsed here, for exactly the amount and recipient, dated after the start, and
 *   claimed by no other command. The device's own claim of success is not enough. Telebirr's fee comes from that SMS.
 * - **Stopped before sending** (FAILED): the device reports FAILED after starting (the menu refused the transfer
 *   before the PIN), and is not quarantined.
 * - Anything else that started is UNKNOWN once the device says so or stays silent past [resultDeadline]; a debit SMS
 *   that arrives later still settles it. Nothing here ever issues a second command for the same payout.
 *
 * While a payout is in flight, the most Telebirr may charge ([feeReserve]) is held in flight beside it, so the wallet
 * reconciles while its fee has left the wallet but not yet the ledger. The reserve is settled against the real fee when
 * the payout succeeds, and released when it fails.
 */
@Service
class DeviceGateway(
    private val jdbc: JdbcClient,
    private val tx: TransactionTemplate,
    private val ids: Ids,
    private val commandKey: CommandKey,
    private val menuScripts: MenuScripts,
    private val ledger: LedgerService,
    // Looked up when used: the gateway is itself a payment provider, which payment intents (and so settlement) need.
    private val settlement: ObjectProvider<PayoutSettlement>,
    private val alerts: Alerts,
    private val audit: AuditTrail,
    private val json: JsonMapper,
    private val devices: Devices,
    private val flags: SystemFlags,
    verifiers: List<ReferenceVerifier>,
    @Value("\${payments.telebirr.wallet-id:}") walletId: String,
    @Value("\${payments.device-gateway.fee-reserve:20.00}") feeReserve: String,
    @param:Value("\${payments.device-gateway.command-ttl:PT5M}") private val commandTtl: Duration,
    @param:Value("\${payments.device-gateway.result-deadline:PT30M}") private val resultDeadline: Duration,
    @param:Value("\${payments.device-gateway.offline-after:PT2M}") private val offlineAfter: Duration,
    @param:Value("\${devices.commands.poll-interval:PT1S}") private val pollInterval: Duration,
) {
    val wallet: String? = walletId.ifBlank { null }
    private val feeReserve = Money.parse(feeReserve)
    private val polling = ConcurrentHashMap.newKeySet<UUID>()

    /**
     * Whether a debit SMS must be confirmed by Verify.ET before a payout counts as sent (VERIFY_ET_PLAN §5): whenever a
     * Verify.ET key is configured. Without one (the prototype until roadmap 2.7), the SMS alone corroborates.
     */
    val verifyPayouts: Boolean = verifiers.any { it.supports(TELEBIRR) }

    /** The payment provider name, which also names the wallet's ledger accounts: `telebirr:main`. */
    val providerName: String get() = "telebirr:" + (wallet ?: throw IllegalStateException("no Telebirr wallet is configured"))

    init {
        require(commandTtl >= Duration.ofMinutes(2) && commandTtl <= Duration.ofMinutes(10)) {
            "a command lives between 2 and 10 minutes: it must be collectable for a while, and the app refuses longer"
        }
        require(!this.feeReserve.isNegative) { "the fee reserve cannot be negative" }
        wallet?.let { require(WALLET.matches(it)) { "invalid wallet id '$it'" } }
    }

    /**
     * Queues the payout as a signed command for the wallet's device. PENDING with the command id as the provider's
     * reference; FAILED only when nothing was queued. Asking again for the same intent reports the existing command.
     */
    fun queue(request: PayoutRequest): ProviderResult {
        val verdict = tx.execute { queueOrFind(request) }
        return verdict.toProviderResult()
    }

    /** What the gateway knows about the payout of intent [reference]. Throws when the outcome is unknown. */
    fun lookup(reference: String): ProviderResult {
        val intentId = runCatching { UUID.fromString(reference) }.getOrNull() ?: return ProviderResult(ProviderStatus.NOT_FOUND)
        val verdict =
            tx.execute {
                val row = lock("intent_id", intentId) ?: return@execute null
                row to evaluate(row)
            } ?: return ProviderResult(ProviderStatus.NOT_FOUND)
        return verdict.second.toProviderResult(verdict.first.id)
    }

    /**
     * Whether a payout can be queued now: the wallet has an assigned device that is ACTIVE, holds a valid integrity
     * ticket, polled within [offlineAfter], and has no payout open. Otherwise payouts wait, without using up attempts.
     */
    @Transactional(readOnly = true)
    fun available(): Boolean {
        val wallet = wallet ?: return false
        if (menuScripts.current == null) return false
        val device = assignedDevice(wallet) ?: return false
        return jdbc
            .sql(
                """
                SELECT device_has_valid_ticket(:device)
                   AND EXISTS (SELECT 1 FROM device_heartbeats
                               WHERE device_id = :device AND last_poll_at > now() - CAST(:offline AS interval))
                   AND NOT EXISTS (SELECT 1 FROM device_commands
                                   WHERE device_id = :device
                                     AND ((state = 'QUEUED' AND now() < expires_at - interval '60 seconds')
                                       OR (state = 'DELIVERED' AND result_status IS NULL
                                           AND (started_at IS NOT NULL OR now() < expires_at))))
                """.trimIndent(),
            ).param("device", device)
            .param("offline", "${offlineAfter.toSeconds()} seconds")
            .query(Boolean::class.java)
            .single()
    }

    /**
     * The long poll: the device's next command, delivered at most once, or null after [wait]. Records that the
     * device asked, so the gateway knows it is online.
     */
    fun next(
        deviceId: UUID,
        wait: Duration,
    ): IssuedCommand? {
        heartbeat(deviceId)
        // One waiting poll per device: a second one at the same time looks once and returns, so no device can tie up
        // request threads by polling in parallel.
        if (!polling.add(deviceId)) return tx.execute { deliver(deviceId) }
        try {
            val deadline = System.nanoTime() + wait.toNanos()
            while (true) {
                tx.execute { deliver(deviceId) }?.let { return it }
                val left = deadline - System.nanoTime()
                if (left <= 0) return null
                Thread.sleep(Duration.ofNanos(left).coerceAtMost(pollInterval))
            }
        } finally {
            polling.remove(deviceId)
        }
    }

    @Transactional
    fun ack(
        deviceId: UUID,
        commandId: UUID,
        ack: CommandAck,
    ): CommandReply {
        val row = lock("id", commandId)?.takeIf { it.deviceId == deviceId } ?: return CommandReply.NotFound
        val column =
            when (ack) {
                CommandAck.VERIFIED -> {
                    if (row.verifiedAt != null) return CommandReply.Accepted
                    if (row.state != DELIVERED) return CommandReply.Refused("the command is ${row.state.lowercase()}")
                    "verified_at"
                }
                CommandAck.STARTED -> {
                    if (row.startedAt != null) return CommandReply.Accepted
                    if (row.state != DELIVERED || row.verifiedAt == null || row.resultStatus != null) {
                        return CommandReply.Refused("the command cannot start: it is ${row.state.lowercase()}, not verified, or finished")
                    }
                    if (!row.now.isBefore(row.expiresAt)) return CommandReply.Refused("the command has expired")
                    if (!hasValidTicket(deviceId)) return CommandReply.Refused("the device has no valid integrity ticket")
                    if (!commandLive(commandId)) {
                        return CommandReply.Refused("the payout is no longer open, or the device no longer pays from the wallet")
                    }
                    "started_at"
                }
                CommandAck.USSD_DONE -> {
                    if (row.ussdDoneAt != null) return CommandReply.Accepted
                    if (row.startedAt == null) return CommandReply.Refused("the command never started")
                    "ussd_done_at"
                }
            }
        jdbc
            .sql("UPDATE device_commands SET $column = now() WHERE id = :id")
            .param("id", commandId)
            .update()
        if (ack == CommandAck.STARTED) audit.record(ENTITY, commandId.toString(), "device:$deviceId", "STARTED")
        return CommandReply.Accepted
    }

    /**
     * Records the device's result, once, then settles the payout as far as the evidence allows. A repeat of the same
     * result is accepted; a different one is refused and raises an alert.
     */
    fun report(
        deviceId: UUID,
        commandId: UUID,
        status: CommandResultStatus,
        reason: String?,
        evidence: Map<String, String>,
    ): CommandReply {
        val reply =
            tx.execute {
                val row = lock("id", commandId)?.takeIf { it.deviceId == deviceId } ?: return@execute CommandReply.NotFound
                if (row.deliveredAt == null) return@execute CommandReply.Refused("the command was never delivered")
                if (row.resultStatus != null) {
                    if (row.resultStatus == status.name) return@execute CommandReply.Accepted
                    alerts.raise(
                        KIND_RESULT_CONFLICT,
                        commandId.toString(),
                        AlertSeverity.CRITICAL,
                        "device reported ${status.name} for a command it had reported ${row.resultStatus}",
                        mapOf("deviceId" to deviceId.toString(), "intentId" to row.intentId.toString()),
                        ACTOR,
                    )
                    return@execute CommandReply.Refused("a different result was already reported")
                }
                jdbc
                    .sql(
                        """
                        UPDATE device_commands
                        SET result_status = :status, result_reason = :reason, result_evidence = CAST(:evidence AS jsonb), reported_at = now()
                        WHERE id = :id
                        """.trimIndent(),
                    ).param("id", commandId)
                    .param("status", status.name)
                    .param("reason", reason?.take(MAX_REASON))
                    .param("evidence", json.writeValueAsString(evidence))
                    .update()
                audit.record(ENTITY, commandId.toString(), "device:$deviceId", "REPORTED", after = mapOf("status" to status.name))
                CommandReply.Accepted
            }
        if (reply == CommandReply.Accepted) settleQuietly(commandId)
        return reply
    }

    /**
     * Operators give up on a command whose device will never report (lost, wiped): a queued one expires, a delivered
     * one gets an UNKNOWN result in the device's place. That frees the device; the payout itself is then settled by
     * the usual rules (never started: FAILED; started: UNKNOWN, for the maker-checker resolution of UNKNOWN payouts).
     */
    @Transactional
    fun abandon(
        commandId: UUID,
        approval: Approval,
    ) {
        val row = lock("id", commandId) ?: throw IllegalArgumentException("no device command $commandId")
        when {
            row.state == QUEUED -> expire(row)
            row.state == DELIVERED && row.resultStatus == null ->
                jdbc
                    .sql(
                        """
                        UPDATE device_commands
                        SET result_status = 'UNKNOWN', result_reason = :reason, result_evidence = '{}'::jsonb, reported_at = now()
                        WHERE id = :id
                        """.trimIndent(),
                    ).param("id", commandId)
                    .param("reason", "abandoned by operators (approval ${approval.id})")
                    .update()
            else -> throw IllegalArgumentException("device command $commandId is already finished")
        }
        audit.record(
            ENTITY,
            commandId.toString(),
            approval.decidedBy ?: ACTOR,
            "ABANDONED",
            after =
                mapOf(
                    "approvalId" to approval.id.toString(),
                ),
        )
        settle(commandId)
    }

    /** A new debit SMS from [deviceId]: settles any started payout it corroborates. */
    fun debitReceived(deviceId: UUID) {
        val started =
            jdbc
                .sql(
                    """
                    SELECT id FROM device_commands
                    WHERE device_id = :device AND started_at IS NOT NULL AND transaction_id IS NULL
                      AND started_at > now() - interval '1 day'
                    ORDER BY started_at
                    """.trimIndent(),
                ).param("device", deviceId)
                .query(UUID::class.java)
                .list()
        started.filterNotNull().forEach { settleQuietly(it) }
    }

    /** Applies what the evidence now says to the command's payment intent. */
    fun settle(commandId: UUID): IntentStatus? =
        tx.execute {
            val row = lock("id", commandId) ?: return@execute null
            val verdict = evaluate(row)
            val observation =
                when (verdict) {
                    is Verdict.Unknown -> Observation.NoAnswer(verdict.reason)
                    else -> Observation.Answer(verdict.toProviderResult(row.id))
                }
            val status = settlement.getObject().apply(row.intentId, observation, ACTOR)
            if (verdict is Verdict.Succeeded && status == IntentStatus.FAILED) {
                contradiction(
                    row,
                    "a debit SMS shows payout ${row.intentId} was sent, but it is recorded as failed and may be paid again",
                    mapOf("transactionId" to verdict.transactionId),
                )
            }
            status
        }

    /**
     * Settles the fee reserve of a device payout whose outcome was just recorded, in the same transaction: against
     * the fee in the debit SMS when it succeeded, released when it failed.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun settleFee(event: PayoutSettled) {
        if (wallet == null || event.provider != providerName) return
        // Read, not locked: the settle path locks the command before the intent, and the resolver's path reaches here
        // holding only the intent. Nothing on the row changes after its outcome is known.
        val row = find(event.intentId) ?: return
        val reserve = row.feeReserve
        when (event.status) {
            IntentStatus.SUCCEEDED -> {
                val fee =
                    row.fee ?: reserve.also {
                        alerts.raise(
                            KIND_FEE_UNKNOWN,
                            row.intentId.toString(),
                            AlertSeverity.WARNING,
                            "payout ${row.intentId} succeeded without a corroborated fee; the reserve was booked as its fee",
                            mapOf("commandId" to row.id.toString()),
                            ACTOR,
                        )
                    }
                val difference = reserve - fee
                post(
                    row.intentId,
                    "fee-settled",
                    "PAYOUT_FEE_SETTLED",
                    listOfNotNull(
                        reserve.takeIf { it.isPositive }?.let { Posting.debit(inFlight(), it) },
                        fee.takeIf { it.isPositive }?.let { Posting.credit(cash(), it) },
                        difference.takeIf { it.isPositive }?.let { Posting.credit(feeExpense(), it) },
                        (-difference).takeIf { it.isPositive }?.let { Posting.debit(feeExpense(), it) },
                    ),
                )
            }
            IntentStatus.FAILED ->
                if (reserve.isPositive) {
                    post(
                        row.intentId,
                        "fee-released",
                        "PAYOUT_FEE_RELEASED",
                        listOf(Posting.debit(inFlight(), reserve), Posting.credit(feeExpense(), reserve)),
                    )
                }
            else -> Unit
        }
    }

    // Queueing ---------------------------------------------------------------------------------------------------------

    private fun queueOrFind(request: PayoutRequest): Pair<UUID?, Verdict> {
        lock("intent_id", request.intentId)?.let { return it.id to evaluate(it) }
        val wallet = wallet ?: return null to Verdict.Failed("no Telebirr wallet is configured")
        val device = assignedDevice(wallet) ?: return null to Verdict.Failed("no payout device is assigned to the wallet")
        val recipient =
            request.destination.value
                .removePrefix("telebirr:")
                .takeIf { request.destination.scheme == "telebirr" && RECIPIENT.matches(it) }
                ?: return null to Verdict.Failed("the destination is not a Telebirr mobile number")
        val script = menuScripts.current ?: return null to Verdict.Failed("no signed menu script")
        // One queue at a time per device, so two workers cannot both find it free.
        jdbc
            .sql("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))")
            .param("key", "device-commands:$device")
            .query()
            .singleValue()
        expireOverdue(device)
        if (hasOpenCommand(device)) return null to Verdict.Failed("the payout device is busy with another payout")

        val id = ids.next()
        val issuedAt = Instant.now().truncatedTo(ChronoUnit.MILLIS)
        val expiresAt = issuedAt.plus(commandTtl)
        val command =
            json.writeValueAsBytes(
                linkedMapOf(
                    "id" to id.toString(),
                    "deviceId" to device.toString(),
                    "type" to "PAYOUT",
                    "issuedAt" to issuedAt.toString(),
                    "expiresAt" to expiresAt.toString(),
                    "payload" to
                        linkedMapOf(
                            "intentId" to request.intentId.toString(),
                            "recipient" to recipient,
                            "amount" to request.amount.toPlainString(),
                            "currency" to "ETB",
                            "menuScript" to script.version.toString(),
                        ),
                ),
            )
        jdbc
            .sql(
                """
                INSERT INTO device_commands (id, device_id, wallet, type, intent_id, amount, recipient, fee_reserve,
                                             command, signature, issued_at, expires_at, state)
                VALUES (:id, :device, :wallet, 'PAYOUT', :intent, :amount, :recipient, :reserve,
                        :command, :signature, :issuedAt, :expiresAt, 'QUEUED')
                """.trimIndent(),
            ).param("id", id)
            .param("device", device)
            .param("wallet", wallet)
            .param("intent", request.intentId)
            .param("amount", request.amount.centimes)
            .param("recipient", recipient)
            .param("reserve", feeReserve.centimes)
            .param("command", command)
            .param("signature", commandKey.sign(command))
            .param("issuedAt", Timestamp.from(issuedAt))
            .param("expiresAt", Timestamp.from(expiresAt))
            .update()
        if (feeReserve.isPositive) {
            post(
                request.intentId,
                "fee-reserved",
                "PAYOUT_FEE_RESERVED",
                listOf(Posting.debit(feeExpense(), feeReserve), Posting.credit(inFlight(), feeReserve)),
            )
        }
        audit.record(
            ENTITY,
            id.toString(),
            ACTOR,
            "QUEUED",
            after = mapOf("intentId" to request.intentId.toString(), "deviceId" to device.toString(), "expiresAt" to expiresAt.toString()),
        )
        return id to Verdict.Pending
    }

    /** Gives up the device's commands that can no longer be collected, or were collected and never started in time. */
    private fun expireOverdue(device: UUID) =
        jdbc
            .sql(
                """
                UPDATE device_commands SET state = 'EXPIRED'
                WHERE device_id = :device
                  AND ((state = 'QUEUED' AND now() >= expires_at - interval '60 seconds')
                    OR (state = 'DELIVERED' AND started_at IS NULL AND result_status IS NULL AND now() >= expires_at))
                """.trimIndent(),
            ).param("device", device)
            .update()

    private fun hasOpenCommand(device: UUID) =
        jdbc
            .sql(
                "SELECT count(*) FROM device_commands WHERE device_id = :device AND (state = 'QUEUED' OR (state = 'DELIVERED' AND result_status IS NULL))",
            ).param("device", device)
            .query(Long::class.java)
            .single() > 0

    private fun heartbeat(deviceId: UUID) {
        jdbc
            .sql(
                """
                INSERT INTO device_heartbeats (device_id, last_poll_at) VALUES (:device, now())
                ON CONFLICT (device_id) DO UPDATE SET last_poll_at = now()
                """.trimIndent(),
            ).param("device", deviceId)
            .update()
    }

    private fun deliver(deviceId: UUID): IssuedCommand? =
        jdbc
            .sql(
                """
                UPDATE device_commands SET state = 'DELIVERED'
                WHERE id = (SELECT id FROM device_commands
                            WHERE device_id = :device AND state = 'QUEUED' AND now() < expires_at - interval '60 seconds'
                              AND device_has_valid_ticket(:device) AND device_command_live(id)
                            ORDER BY created_at LIMIT 1
                            FOR UPDATE SKIP LOCKED)
                RETURNING id, command, signature
                """.trimIndent(),
            ).param("device", deviceId)
            .query { rs, _ -> IssuedCommand(rs.getObject("id", UUID::class.java), rs.getBytes("command"), rs.getBytes("signature")) }
            .optional()
            .orElse(null)
            ?.also { audit.record(ENTITY, it.id.toString(), "device:$deviceId", "DELIVERED") }

    // Judging the evidence ---------------------------------------------------------------------------------------------

    private sealed interface Verdict {
        data object Pending : Verdict

        data class Succeeded(
            val transactionId: String,
            val fee: Money,
        ) : Verdict

        data class Failed(
            val reason: String,
        ) : Verdict

        data class Unknown(
            val reason: String,
        ) : Verdict
    }

    private fun Pair<UUID?, Verdict>.toProviderResult(): ProviderResult = second.toProviderResult(first)

    private fun Verdict.toProviderResult(commandId: UUID?): ProviderResult =
        when (this) {
            Verdict.Pending -> ProviderResult(ProviderStatus.PENDING, providerReference = commandId.toString())
            is Verdict.Succeeded ->
                ProviderResult(
                    ProviderStatus.SUCCEEDED,
                    providerReference = commandId.toString(),
                    detail = "telebirr transaction $transactionId",
                )
            is Verdict.Failed -> ProviderResult(ProviderStatus.FAILED, detail = reason)
            is Verdict.Unknown -> throw ProviderException("device payout $commandId: $reason")
        }

    private fun evaluate(row: CommandRow): Verdict {
        if (row.transactionId != null) return Verdict.Succeeded(row.transactionId, row.fee!!)
        if (row.startedAt != null) (verified(row) ?: corroborate(row))?.let { return it }
        return when (row.state) {
            EXPIRED -> Verdict.Failed(if (row.deliveredAt == null) NOT_COLLECTED else NOT_STARTED)
            QUEUED ->
                if (!row.now.isBefore(row.expiresAt.minus(DELIVERY_MARGIN))) {
                    expire(row)
                    Verdict.Failed(NOT_COLLECTED)
                } else {
                    Verdict.Pending
                }
            else -> if (row.startedAt == null) unstarted(row) else started(row)
        }
    }

    /** Delivered, never started: the app cannot have dialled. */
    private fun unstarted(row: CommandRow): Verdict =
        when (row.resultStatus) {
            null ->
                if (!row.now.isBefore(row.expiresAt)) {
                    expire(row)
                    Verdict.Failed(NOT_STARTED)
                } else {
                    Verdict.Pending
                }
            CommandResultStatus.SUCCEEDED.name -> {
                contradiction(row, "the device reported success for a payout it never started", emptyMap())
                Verdict.Unknown("the device reported success for a payout it never started")
            }
            else -> Verdict.Failed("the device did not start the payout (${row.resultStatus}: ${row.resultReason ?: "no reason"})")
        }

    /** Started: it may have been sent. Only the evidence or a trusted FAILED decides. */
    private fun started(row: CommandRow): Verdict {
        val waiting = row.now.isBefore(row.expiresAt.plus(resultDeadline))
        return when (row.resultStatus) {
            CommandResultStatus.FAILED.name ->
                when {
                    !deviceActive(row.deviceId) -> Verdict.Unknown("a quarantined device reported the payout as failed")
                    // A debit SMS may still be on its way if the device is wrong; failing at once would pay again.
                    row.now.isBefore(row.reportedAt!!.plus(FAILED_QUIET)) -> Verdict.Pending
                    else -> Verdict.Failed("the transfer stopped before it was sent: ${row.resultReason ?: "no reason"}")
                }
            CommandResultStatus.REJECTED.name -> Verdict.Unknown("the device rejected the command after starting it")
            CommandResultStatus.UNKNOWN.name -> Verdict.Unknown(row.resultReason ?: "the device does not know whether it was sent")
            CommandResultStatus.SUCCEEDED.name ->
                if (waiting) Verdict.Pending else Verdict.Unknown("no debit SMS corroborates the success the device reported")
            else -> if (waiting) Verdict.Pending else Verdict.Unknown("the device has not reported")
        }
    }

    /**
     * Where Verify.ET checks payouts: what the check of this payout's debit SMS concluded. Null when no SMS is under
     * check yet. Only a receipt that matches makes it SUCCEEDED; while the check runs the payout waits, and a mismatch
     * or a missing receipt leaves it UNKNOWN for operators, never FAILED.
     */
    private fun verified(row: CommandRow): Verdict? {
        if (!verifyPayouts) return null
        val check =
            jdbc
                .sql("SELECT transaction_id, fee, status, decision_reason FROM payout_verifications WHERE command_id = :id")
                .param("id", row.id)
                .query { rs, _ ->
                    VerificationRow(
                        rs.getString("transaction_id"),
                        Money.ofCentimes(rs.getLong("fee")),
                        rs.getString("status"),
                        rs.getString("decision_reason"),
                    )
                }.optional()
                .orElse(null) ?: return null
        return when (check.status) {
            PayoutVerifications.VERIFIED -> record(row, check.transactionId, check.fee)
            PayoutVerifications.PENDING ->
                if (row.now.isBefore(row.expiresAt.plus(resultDeadline))) {
                    Verdict.Pending
                } else {
                    Verdict.Unknown("the debit SMS is still being checked with Verify.ET")
                }
            else -> Verdict.Unknown("Verify.ET did not confirm the debit SMS: ${check.reason ?: check.status}")
        }
    }

    /**
     * Looks for the debit SMS of a started payout among the device's stored SMS: re-parsed here, for exactly the
     * amount, to a number that fits the recipient, written after the payout started, and not already claimed. An SMS
     * that fits more than one started payout settles none of them and raises an alert. Where Verify.ET checks payouts,
     * the SMS found is handed to [PayoutVerifications] and the payout waits for its answer.
     */
    private fun corroborate(row: CommandRow): Verdict? {
        val local = localNumber(row.recipient)
        val stored =
            jdbc
                .sql(
                    """
                    SELECT e.dedupe_key, e.payload ->> 'sender' AS sender, e.payload ->> 'body' AS body, e.received_at
                    FROM event_inbox e
                    WHERE e.source = :source AND e.event_type = 'telebirr.sms.debit' AND e.signature_valid
                      AND e.received_at >= :started
                      AND NOT EXISTS (SELECT 1 FROM device_commands c WHERE c.transaction_id = e.dedupe_key)
                    AND NOT EXISTS (SELECT 1 FROM payout_verifications v WHERE v.transaction_id = e.dedupe_key)
                    ORDER BY e.seq
                    """.trimIndent(),
                ).param("source", "device:${row.deviceId}")
                .param("started", Timestamp.from(row.startedAt))
                .query {
                    rs,
                    _,
                    ->
                    StoredSms(
                        rs.getString("dedupe_key"),
                        rs.getString("sender"),
                        rs.getString("body"),
                        rs.getTimestamp("received_at").toInstant(),
                    )
                }.list()
        for (sms in stored) {
            val parsed = TelebirrSmsParser.parse(sms.sender, sms.body) ?: continue
            val written = parsed.occurredAt?.toInstant() ?: continue
            if (parsed.kind != TelebirrSmsKind.DEBIT || parsed.transactionId != sms.key) continue
            if (parsed.amount != row.amount || !phoneMatches(parsed.counterpartyPhone, local)) continue
            if (written.isBefore(row.startedAt!!.minus(SMS_CLOCK_SKEW)) || written.isAfter(sms.receivedAt.plus(SMS_CLOCK_SKEW))) continue
            // Telebirr wrote it after this device had reported: its USSD session was over by then, so not its payout.
            if (row.reportedAt != null && written.isAfter(row.reportedAt.plus(SMS_CLOCK_SKEW))) continue
            if (rivals(row, sms.receivedAt, written) > 0) {
                alerts.raise(
                    KIND_AMBIGUOUS_SMS,
                    sms.key,
                    AlertSeverity.WARNING,
                    "debit SMS ${sms.key} fits more than one started payout; an operator must match it",
                    mapOf("commandId" to row.id.toString()),
                    ACTOR,
                )
                continue
            }
            val fee = (parsed.serviceFee ?: Money.ZERO) + (parsed.vat ?: Money.ZERO)
            if (fee > row.feeReserve) {
                alerts.raise(
                    KIND_FEE_OVER_RESERVE,
                    row.id.toString(),
                    AlertSeverity.WARNING,
                    "Telebirr charged ${fee.toPlainString()} ETB, more than the ${row.feeReserve.toPlainString()} ETB fee reserve: " +
                        "raise payments.device-gateway.fee-reserve, or reconciliation may pause payouts",
                    mapOf("intentId" to row.intentId.toString()),
                    ACTOR,
                )
            }
            if (verifyPayouts) {
                jdbc
                    .sql("INSERT INTO payout_verifications (command_id, transaction_id, fee) VALUES (:id, :txn, :fee)")
                    .param("id", row.id)
                    .param("txn", sms.key)
                    .param("fee", fee.centimes)
                    .update()
                audit.record(ENTITY, row.id.toString(), ACTOR, "VERIFYING", after = mapOf("transactionId" to sms.key))
                return Verdict.Pending
            }
            return record(row, sms.key, fee)
        }
        return null
    }

    /** Records the debit SMS that shows the payout was sent, and what Telebirr charged for it. */
    private fun record(
        row: CommandRow,
        transactionId: String,
        fee: Money,
    ): Verdict.Succeeded {
        jdbc
            .sql("UPDATE device_commands SET transaction_id = :txn, fee = :fee, corroborated_at = now() WHERE id = :id")
            .param("txn", transactionId)
            .param("fee", fee.centimes)
            .param("id", row.id)
            .update()
        audit.record(
            ENTITY,
            row.id.toString(),
            ACTOR,
            "CORROBORATED",
            after =
                mapOf(
                    "transactionId" to transactionId,
                    "fee" to fee.toPlainString(),
                ),
        )
        return Verdict.Succeeded(transactionId, fee)
    }

    /**
     * Other started, unsettled payouts of the same device that the same SMS would fit: started before it arrived and
     * not too long after it was written, and not reported before it was written (their session was over by then).
     */
    private fun rivals(
        row: CommandRow,
        received: Instant,
        written: Instant,
    ) = jdbc
        .sql(
            """
            SELECT count(*) FROM device_commands
            WHERE device_id = :device AND id <> :id AND started_at IS NOT NULL AND started_at <= :received
              AND started_at <= CAST(:written AS timestamptz) + CAST(:skew AS interval)
              AND (reported_at IS NULL OR reported_at >= CAST(:written AS timestamptz) - CAST(:skew AS interval))
              AND transaction_id IS NULL AND amount = :amount AND recipient = :recipient
            """.trimIndent(),
        ).param("device", row.deviceId)
        .param("id", row.id)
        .param("received", Timestamp.from(received))
        .param("written", Timestamp.from(written))
        .param("skew", "${SMS_CLOCK_SKEW.toSeconds()} seconds")
        .param("amount", row.amount.centimes)
        .param("recipient", row.recipient)
        .query(Long::class.java)
        .single()

    /**
     * The device's word and the evidence disagree, so money may leave twice: payouts stop and the device is
     * quarantined until operators have looked.
     */
    private fun contradiction(
        row: CommandRow,
        message: String,
        details: Map<String, Any?>,
    ) {
        alerts.raise(
            KIND_CONTRADICTION,
            row.intentId.toString(),
            AlertSeverity.CRITICAL,
            message,
            details + mapOf("commandId" to row.id.toString(), "deviceId" to row.deviceId.toString()),
            ACTOR,
        )
        flags.makeSafe(SystemFlag.PAYOUTS_PAUSED, ACTOR, "device payout contradiction: $message")
        devices.quarantine(row.deviceId, "its payout report contradicts the evidence: $message", ACTOR)
    }

    private fun expire(row: CommandRow) {
        jdbc
            .sql("UPDATE device_commands SET state = 'EXPIRED' WHERE id = :id")
            .param("id", row.id)
            .update()
        audit.record(ENTITY, row.id.toString(), ACTOR, "EXPIRED")
    }

    private fun settleQuietly(commandId: UUID) {
        try {
            settle(commandId)
        } catch (e: RuntimeException) {
            // The resolver looks the payout up again; nothing is lost.
            log.error("could not settle device command {}", commandId, e)
        }
    }

    // Data -------------------------------------------------------------------------------------------------------------

    private class StoredSms(
        val key: String,
        val sender: String,
        val body: String,
        val receivedAt: Instant,
    ) {
        override fun toString() = "StoredSms($key)"
    }

    private class VerificationRow(
        val transactionId: String,
        val fee: Money,
        val status: String,
        val reason: String?,
    ) {
        override fun toString() = "VerificationRow($transactionId, $status)"
    }

    private class CommandRow(
        val id: UUID,
        val deviceId: UUID,
        val intentId: UUID,
        val amount: Money,
        val recipient: String,
        val feeReserve: Money,
        val expiresAt: Instant,
        val state: String,
        val deliveredAt: Instant?,
        val verifiedAt: Instant?,
        val startedAt: Instant?,
        val ussdDoneAt: Instant?,
        val resultStatus: String?,
        val resultReason: String?,
        val reportedAt: Instant?,
        val transactionId: String?,
        val fee: Money?,
        /** The database's clock: every time on the row is from it. */
        val now: Instant,
    ) {
        override fun toString() = "CommandRow($id, $state)"
    }

    private fun lock(
        column: String,
        value: UUID,
    ): CommandRow? =
        jdbc
            .sql("SELECT c.*, now() AS db_now FROM device_commands c WHERE c.$column = :value FOR UPDATE")
            .param("value", value)
            .query { rs, _ -> rs.toRow() }
            .optional()
            .orElse(null)

    private fun find(intentId: UUID): CommandRow? =
        jdbc
            .sql("SELECT c.*, now() AS db_now FROM device_commands c WHERE c.intent_id = :intent")
            .param("intent", intentId)
            .query { rs, _ -> rs.toRow() }
            .optional()
            .orElse(null)

    private fun ResultSet.toRow() =
        CommandRow(
            id = getObject("id", UUID::class.java),
            deviceId = getObject("device_id", UUID::class.java),
            intentId = getObject("intent_id", UUID::class.java),
            amount = Money.ofCentimes(getLong("amount")),
            recipient = getString("recipient"),
            feeReserve = Money.ofCentimes(getLong("fee_reserve")),
            expiresAt = getTimestamp("expires_at").toInstant(),
            state = getString("state"),
            deliveredAt = getTimestamp("delivered_at")?.toInstant(),
            verifiedAt = getTimestamp("verified_at")?.toInstant(),
            startedAt = getTimestamp("started_at")?.toInstant(),
            ussdDoneAt = getTimestamp("ussd_done_at")?.toInstant(),
            resultStatus = getString("result_status"),
            resultReason = getString("result_reason"),
            reportedAt = getTimestamp("reported_at")?.toInstant(),
            transactionId = getString("transaction_id"),
            fee = getObject("fee")?.let { Money.ofCentimes(getLong("fee")) },
            now = getTimestamp("db_now").toInstant(),
        )

    private fun assignedDevice(wallet: String): UUID? =
        jdbc
            .sql("SELECT device_id FROM payout_device_assignments WHERE wallet = :wallet ORDER BY seq DESC LIMIT 1")
            .param("wallet", wallet)
            .query(UUID::class.java)
            .optional()
            .orElse(null)

    private fun commandLive(commandId: UUID) =
        jdbc
            .sql("SELECT device_command_live(:id)")
            .param("id", commandId)
            .query(Boolean::class.java)
            .single()

    private fun hasValidTicket(device: UUID) =
        jdbc
            .sql("SELECT device_has_valid_ticket(:device)")
            .param("device", device)
            .query(Boolean::class.java)
            .single()

    private fun deviceActive(device: UUID) =
        jdbc
            .sql("SELECT status = 'ACTIVE' FROM devices WHERE id = :device")
            .param("device", device)
            .query(Boolean::class.java)
            .single()

    // Ledger -----------------------------------------------------------------------------------------------------------

    private fun post(
        intentId: UUID,
        step: String,
        kind: String,
        postings: List<Posting>,
    ) {
        if (postings.size < 2) return
        ledger.post(JournalRequest("device-payout:$intentId:$step", kind, postings, description = "device payout $intentId"))
    }

    private fun cash() = account("asset:provider:$providerName", AccountType.ASSET)

    private fun inFlight() = account("clearing:payouts_in_flight:$providerName", AccountType.CLEARING)

    private fun feeExpense() = account("expense:provider_fees:$providerName", AccountType.EXPENSE)

    private fun account(
        code: String,
        type: AccountType,
    ) = AccountCode(code).also { ledger.openAccount(it, type, BalanceStrategy.SNAPSHOT) }

    companion object {
        const val ENTITY = "device_command"
        const val TELEBIRR = "telebirr"
        const val ACTOR = "system:device-gateway"
        const val KIND_CONTRADICTION = "DEVICE_PAYOUT_CONTRADICTION"
        const val KIND_AMBIGUOUS_SMS = "DEVICE_PAYOUT_AMBIGUOUS_SMS"
        const val KIND_RESULT_CONFLICT = "DEVICE_RESULT_CONFLICT"
        const val KIND_FEE_UNKNOWN = "DEVICE_PAYOUT_FEE_UNKNOWN"
        const val KIND_FEE_OVER_RESERVE = "DEVICE_PAYOUT_FEE_OVER_RESERVE"
        private const val QUEUED = "QUEUED"
        private const val DELIVERED = "DELIVERED"
        private const val EXPIRED = "EXPIRED"
        private const val NOT_COLLECTED = "the device did not collect the payout command in time"
        private const val NOT_STARTED = "the device did not start the payout before its command expired"
        private const val MAX_REASON = 500

        /** The device's clock may be up to 60 s ahead of ours (signed requests allow that much). */
        private val DELIVERY_MARGIN: Duration = Duration.ofSeconds(60)

        /** How far Telebirr's clock, as written in an SMS, may be from ours. */
        private val SMS_CLOCK_SKEW: Duration = Duration.ofMinutes(5)

        /**
         * How long a FAILED from a started payout waits before it counts: longer than an SMS's clock skew, so a debit
         * SMS from a device that was wrong still arrives in time, and the retry's SMS can never be mistaken for it.
         */
        private val FAILED_QUIET: Duration = SMS_CLOCK_SKEW.plusMinutes(1)

        /** Ethio telecom numbers: the ones a Telebirr debit SMS shows in a form we can match (`2519****1234`). */
        private val RECIPIENT = Regex("^(?:2519\\d{8}|09\\d{8})$")
        private val WALLET = Regex("^[a-z0-9][a-z0-9_-]*$")
        private val log = LoggerFactory.getLogger(DeviceGateway::class.java)

        fun localNumber(msisdn: String): String = TelebirrNumbers.local(msisdn)

        fun phoneMatches(
            shown: String?,
            local: String,
        ): Boolean = TelebirrNumbers.matches(shown, local)
    }
}

/** Books a device payout's fee in the transaction that records its outcome, so the ledger never shows one without the other. */
@Component
class DeviceGatewayFees(
    private val gateway: DeviceGateway,
) {
    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    fun on(event: PayoutSettled) = gateway.settleFee(event)
}

/** The device gateway as a payment provider: `telebirr:{wallet}`, paying Telebirr numbers from the wallet's phone. */
class DeviceGatewayProvider(
    private val gateway: DeviceGateway,
    minPayout: Money,
    maxPayout: Money,
) : PaymentProvider {
    override val name = gateway.providerName

    override val capabilities =
        ProviderCapabilities(setOf(ProviderOperation.PAYOUT, ProviderOperation.PAYOUT_LOOKUP), setOf("telebirr"), minPayout, maxPayout)

    override fun submitPayout(request: PayoutRequest) = gateway.queue(request)

    override fun lookupPayout(reference: String) = gateway.lookup(reference)

    override fun available() = gateway.available()
}

/**
 * Registers the device gateway only when asked for (`payments.device-gateway.enabled=true`), and refuses to start
 * without what it needs: a wallet, the command key, and a menu script.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "payments.device-gateway", name = ["enabled"], havingValue = "true")
class DeviceGatewayConfiguration {
    @Bean
    fun deviceGatewayProvider(
        gateway: DeviceGateway,
        commandKey: CommandKey,
        menuScripts: MenuScripts,
        @Value("\${payments.device-gateway.min-payout:1.00}") min: String,
        @Value("\${payments.device-gateway.max-payout:10000.00}") max: String,
    ): DeviceGatewayProvider {
        require(gateway.wallet != null) { "the device gateway needs payments.telebirr.wallet-id" }
        require(commandKey.configured) { "the device gateway needs devices.command-key.private-key" }
        require(menuScripts.current != null) { "the device gateway needs a menu script" }
        return DeviceGatewayProvider(gateway, Money.parse(min), Money.parse(max))
    }
}

/** ABANDON_DEVICE_COMMAND {commandId}: frees a device whose open command will never be reported. Maker-checker. */
@Component
class AbandonDeviceCommandHandler(
    private val gateway: DeviceGateway,
) : ApprovalHandler {
    override val action = "ABANDON_DEVICE_COMMAND"

    override fun validate(payload: Map<String, Any?>) {
        UUID.fromString(payload["commandId"] as? String ?: throw IllegalArgumentException("ABANDON_DEVICE_COMMAND needs 'commandId'"))
    }

    override fun execute(approval: Approval) {
        validate(approval.payload)
        gateway.abandon(UUID.fromString(approval.string("commandId")), approval)
    }
}

/**
 * ASSIGN_PAYOUT_DEVICE {wallet, deviceId}: makes an ACTIVE device the one that pays out from a wallet. Maker-checker,
 * because whoever holds that device spends the wallet's money; the database accepts the assignment only with this
 * approval, once.
 */
@Component
class AssignPayoutDeviceHandler(
    private val jdbc: JdbcClient,
    private val ids: Ids,
    private val audit: AuditTrail,
) : ApprovalHandler {
    override val action = "ASSIGN_PAYOUT_DEVICE"

    override fun validate(payload: Map<String, Any?>) {
        val wallet = payload["wallet"] as? String ?: throw IllegalArgumentException("ASSIGN_PAYOUT_DEVICE needs 'wallet'")
        require(Regex("^[a-z0-9][a-z0-9_-]*$").matches(wallet)) { "invalid wallet id" }
        UUID.fromString(payload["deviceId"] as? String ?: throw IllegalArgumentException("ASSIGN_PAYOUT_DEVICE needs 'deviceId'"))
    }

    override fun execute(approval: Approval) {
        validate(approval.payload)
        val id = ids.next()
        jdbc
            .sql(
                """
                INSERT INTO payout_device_assignments (id, wallet, device_id, approval_id, assigned_by)
                VALUES (:id, :wallet, :device, :approval, :by)
                """.trimIndent(),
            ).param("id", id)
            .param("wallet", approval.string("wallet"))
            .param("device", UUID.fromString(approval.string("deviceId")))
            .param("approval", approval.id)
            .param("by", approval.decidedBy!!)
            .update()
        audit.record(
            "payout_device_assignment",
            id.toString(),
            approval.decidedBy,
            "ASSIGNED",
            after = mapOf("wallet" to approval.string("wallet"), "deviceId" to approval.string("deviceId")),
        )
    }
}
