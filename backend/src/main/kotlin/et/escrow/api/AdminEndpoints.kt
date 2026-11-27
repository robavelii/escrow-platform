package et.escrow.api

import et.escrow.api.contract.admin.ApprovalsApi
import et.escrow.api.contract.admin.ControlsApi
import et.escrow.api.contract.admin.DevicesApi
import et.escrow.api.contract.admin.QueuesApi
import et.escrow.api.contract.admin.VerifyEtApi
import et.escrow.api.contract.admin.model.Alert
import et.escrow.api.contract.admin.model.AlertList
import et.escrow.api.contract.admin.model.Approval
import et.escrow.api.contract.admin.model.ApprovalList
import et.escrow.api.contract.admin.model.ApprovalRequest
import et.escrow.api.contract.admin.model.AuditEvent
import et.escrow.api.contract.admin.model.AuditEvents
import et.escrow.api.contract.admin.model.Controls
import et.escrow.api.contract.admin.model.ControlsFlagsInner
import et.escrow.api.contract.admin.model.ControlsLimitsInner
import et.escrow.api.contract.admin.model.Decision
import et.escrow.api.contract.admin.model.DeviceList
import et.escrow.api.contract.admin.model.DeviceListItemsInner
import et.escrow.api.contract.admin.model.EnrolmentCode
import et.escrow.api.contract.admin.model.EscrowDetail
import et.escrow.api.contract.admin.model.EscrowDetailClaimsInner
import et.escrow.api.contract.admin.model.EscrowDetailPayoutsInner
import et.escrow.api.contract.admin.model.EscrowSummary
import et.escrow.api.contract.admin.model.EscrowSummaryList
import et.escrow.api.contract.admin.model.LedgerEntries
import et.escrow.api.contract.admin.model.LedgerEntriesItemsInner
import et.escrow.api.contract.admin.model.LowerLimit
import et.escrow.api.contract.admin.model.Overview
import et.escrow.api.contract.admin.model.OverviewProvidersInner
import et.escrow.api.contract.admin.model.OverviewQueues
import et.escrow.api.contract.admin.model.OverviewWalletsInner
import et.escrow.api.contract.admin.model.OverviewWalletsInnerReconciliation
import et.escrow.api.contract.admin.model.PayoutList
import et.escrow.api.contract.admin.model.PayoutListItemsInner
import et.escrow.api.contract.admin.model.Reason
import et.escrow.api.contract.admin.model.ReceiptList
import et.escrow.api.contract.admin.model.ReceiptListItemsInner
import et.escrow.api.contract.admin.model.ReceiptLookup
import et.escrow.api.contract.admin.model.ReceiptLookupPoll
import et.escrow.api.contract.admin.model.ReceiptLookupReceipt
import et.escrow.api.contract.admin.model.ReceiptLookupRecorded
import et.escrow.api.contract.admin.model.ReceiptLookupRequest
import et.escrow.api.contract.admin.model.ReturnList
import et.escrow.api.contract.admin.model.ReturnListItemsInner
import et.escrow.audit.AuditTrail
import et.escrow.devices.EnrolmentCodes
import et.escrow.devices.TooManyEnrolmentCodesException
import et.escrow.escrow.EscrowService
import et.escrow.escrow.EscrowState
import et.escrow.escrow.EscrowView
import et.escrow.identity.CurrentUsers
import et.escrow.identity.Profiles
import et.escrow.ops.Alerts
import et.escrow.ops.Approvals
import et.escrow.ops.Limit
import et.escrow.ops.Limits
import et.escrow.ops.SystemFlag
import et.escrow.ops.SystemFlags
import et.escrow.payments.DepositClaims
import et.escrow.payments.PaymentIntents
import et.escrow.payments.PaymentProviders
import et.escrow.payments.ReceiptLookups
import et.escrow.payments.SimulatedProvider
import et.escrow.payments.VerificationOutcome
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.RestController
import java.util.UUID
import et.escrow.api.contract.admin.EscrowsApi as AdminEscrowsApi
import et.escrow.api.contract.admin.model.Money as ApiMoney
import et.escrow.audit.AuditEvent as DomainAuditEvent
import et.escrow.ops.Alert as DomainAlert
import et.escrow.ops.Approval as DomainApproval
import et.escrow.shared.Money as DomainMoney

/**
 * admin-api v1 (roadmap 4.4, part 1): the operator console's queues, one escrow in full with its ledger and audit
 * trail (read-only), maker-checker approvals, the kill switch, alerts and device health. Every write goes through a
 * domain service that records it in the audit trail under the operator's id.
 */
@RestController
class AdminEndpoints(
    private val users: CurrentUsers,
    private val reads: AdminReads,
    private val escrows: EscrowService,
    private val claims: DepositClaims,
    private val intents: PaymentIntents,
    private val audit: AuditTrail,
    private val approvals: Approvals,
    private val flags: SystemFlags,
    private val limits: Limits,
    private val alerts: Alerts,
    private val lookups: ReceiptLookups,
    private val enrolmentCodes: EnrolmentCodes,
    private val providers: PaymentProviders,
    private val profiles: Profiles,
) : QueuesApi,
    AdminEscrowsApi,
    ApprovalsApi,
    ControlsApi,
    DevicesApi,
    VerifyEtApi {
    // Queues -----------------------------------------------------------------------------------------------------------

    override fun listUnknownPayouts(): ResponseEntity<PayoutList> =
        ResponseEntity.ok(
            PayoutList(
                reads.unknownPayouts().map {
                    PayoutListItemsInner(
                        intentId = it.intentId,
                        escrowId = it.escrowId,
                        escrowReference = it.escrowReference,
                        kind = PayoutListItemsInner.Kind.valueOf(it.kind),
                        amount = money(it.amount),
                        provider = it.provider,
                        status = it.status,
                        providerReference = it.providerReference,
                        submittedAt = it.submittedAt,
                    )
                },
            ),
        )

    override fun listReturns(): ResponseEntity<ReturnList> =
        ResponseEntity.ok(
            ReturnList(
                intents.returns(RETURNS_SHOWN).map {
                    ReturnListItemsInner(
                        it.id,
                        it.receiptTransactionId!!,
                        money(it.amount),
                        masked(it.destination.value.substringAfter(':')),
                        it.provider,
                        ReturnListItemsInner.Status.valueOf(it.status.name),
                        it.createdAt,
                        it.providerReference,
                        it.submittedAt,
                    )
                },
            ),
        )

    override fun listDepositReview(): ResponseEntity<EscrowSummaryList> = summaries("DEPOSIT_REVIEW")

    override fun listDisputes(): ResponseEntity<EscrowSummaryList> = summaries("DISPUTED")

    override fun listUnallocatedReceipts(): ResponseEntity<ReceiptList> =
        ResponseEntity.ok(
            ReceiptList(
                reads.unallocatedReceipts().map {
                    ReceiptListItemsInner(
                        it.transactionId,
                        it.wallet,
                        money(it.amount),
                        it.recordedBy,
                        it.recordedAt,
                    )
                },
            ),
        )

    // Escrows, ledger and audit (read-only) ------------------------------------------------------------------------------

    override fun searchEscrows(
        q: String?,
        state: List<String>?,
        limit: Int,
    ): ResponseEntity<EscrowSummaryList> {
        val states = state.orEmpty().toSet()
        val unknown = states - EscrowState.entries.map { it.name }.toSet()
        if (unknown.isNotEmpty()) throw ApiProblem(HttpStatus.BAD_REQUEST, "malformed", "No such escrow state: ${unknown.joinToString()}.")
        val found = reads.searchEscrows(EscrowSearch.of(q), states, limit.coerceIn(1, SEARCH_MAX))
        return ResponseEntity.ok(EscrowSummaryList(found.map { summary(escrows.find(it)) }))
    }

    override fun getEscrowDetail(escrowId: UUID): ResponseEntity<EscrowDetail> {
        val escrow = escrows.find(escrowId)
        val people = names(listOf(escrow.buyerId, escrow.sellerId))
        return ResponseEntity.ok(
            EscrowDetail(
                summary = summary(escrow),
                buyerName = people[escrow.buyerId],
                sellerName = people[escrow.sellerId],
                claims =
                    claims.forEscrow(escrowId).map {
                        EscrowDetailClaimsInner(it.id, it.reference, it.status.name, it.decision)
                    },
                payouts =
                    intents.forEscrow(escrowId).map {
                        EscrowDetailPayoutsInner(
                            intentId = it.id,
                            kind = it.kind.name,
                            amount = money(it.amount),
                            status = it.status.name,
                            provider = it.provider,
                            providerReference = it.providerReference,
                            destination = it.destination.value,
                            submittedAt = it.submittedAt,
                            completedAt = it.completedAt,
                        )
                    },
                history = events(audit.history(EscrowService.ENTITY, escrowId.toString())),
                payoutDestination = escrow.payoutDestination,
                refundDestination = escrow.refundDestination,
            ),
        )
    }

    override fun getEscrowLedger(escrowId: UUID): ResponseEntity<LedgerEntries> {
        escrows.find(escrowId)
        return ResponseEntity.ok(
            LedgerEntries(
                reads.ledger(escrowId).map {
                    LedgerEntriesItemsInner(it.at, it.kind, it.account, LedgerEntriesItemsInner.Side.valueOf(it.side), money(it.amount))
                },
            ),
        )
    }

    /** One operator may turn a deposit down: nothing moves, and money that did arrive stays unallocated. */
    override fun rejectDeposit(
        idempotencyKey: String,
        escrowId: UUID,
        reason: Reason,
    ): ResponseEntity<EscrowSummary> = ResponseEntity.ok(summary(escrows.rejectDeposit(escrowId, users.current().actor, reason(reason))))

    override fun getAuditTrail(
        entityType: String,
        entityId: String,
    ): ResponseEntity<AuditEvents> = ResponseEntity.ok(AuditEvents(events(audit.history(entityType, entityId))))

    // Approvals (maker-checker) ------------------------------------------------------------------------------------------

    override fun listPendingApprovals(): ResponseEntity<ApprovalList> = ResponseEntity.ok(ApprovalList(approvalList(approvals.pending())))

    override fun requestApproval(
        idempotencyKey: String,
        approvalRequest: ApprovalRequest,
    ): ResponseEntity<Approval> {
        val operator = users.current()
        val requested =
            invalidApproval {
                approvals.request(
                    approvalRequest.action,
                    approvalRequest.payload,
                    approvalRequest.reason.trim(),
                    operator.actor,
                )
            }
        return ResponseEntity.status(HttpStatus.CREATED).body(approvalList(listOf(requested)).single())
    }

    override fun approveApproval(
        idempotencyKey: String,
        approvalId: UUID,
        decision: Decision?,
    ): ResponseEntity<Approval> =
        ResponseEntity.ok(
            approvalList(
                listOf(
                    invalidApproval {
                        approvals.approve(approvalId, users.current().actor, decision?.note)
                    },
                ),
            ).single(),
        )

    override fun rejectApproval(
        idempotencyKey: String,
        approvalId: UUID,
        decision: Decision,
    ): ResponseEntity<Approval> {
        val note =
            decision.note?.takeIf { it.isNotBlank() } ?: throw ApiProblem(HttpStatus.BAD_REQUEST, "malformed", "A rejection needs a note.")
        return ResponseEntity.ok(approvalList(listOf(approvals.reject(approvalId, users.current().actor, note))).single())
    }

    override fun cancelApproval(
        idempotencyKey: String,
        approvalId: UUID,
    ): ResponseEntity<Approval> = ResponseEntity.ok(approvalList(listOf(approvals.cancel(approvalId, users.current().actor))).single())

    // Controls -------------------------------------------------------------------------------------------------------

    override fun getControls(): ResponseEntity<Controls> = ResponseEntity.ok(controls())

    override fun getOverview(): ResponseEntity<Overview> {
        val queues = reads.queueCounts()
        return ResponseEntity.ok(
            Overview(
                payoutsPaused = flags.isOn(SystemFlag.PAYOUTS_PAUSED),
                providers =
                    providers.names.sorted().map { name ->
                        OverviewProvidersInner(name, providers.find(name)?.available() == true, name == SimulatedProvider.NAME)
                    },
                wallets =
                    reads.wallets().map {
                        OverviewWalletsInner(
                            wallet = it.wallet,
                            number = it.number,
                            balance = it.balance?.let(::money),
                            observedAt = it.observedAt,
                            reconciliation =
                                it.reconciliation?.let { status ->
                                    OverviewWalletsInnerReconciliation(
                                        OverviewWalletsInnerReconciliation.Status.valueOf(status),
                                        it.reconciledAt!!,
                                        it.difference?.let(::money),
                                    )
                                },
                        )
                    },
                paidOutToday = money(limits.reservedToday()),
                dailyPayoutLimit = money(limits.get(Limit.DAILY_PAYOUT_MAX)),
                queues =
                    OverviewQueues(
                        queues.payoutsUnknown,
                        queues.depositReview,
                        queues.disputes,
                        queues.unallocatedReceipts,
                        queues.returns,
                    ),
                approvalsWaitingForYou = reads.approvalsWaitingFor(users.current().actor),
                openAlerts = reads.openAlerts(),
            ),
        )
    }

    /** The kill switch: one operator makes things safer alone. Lifting it again is SET_FLAG maker-checker. */
    override fun makeFlagSafe(
        idempotencyKey: String,
        key: String,
        reason: Reason,
    ): ResponseEntity<Controls> {
        val flag =
            SystemFlag.entries.firstOrNull { it.key == key } ?: throw ApiProblem(HttpStatus.NOT_FOUND, "not-found", "No such flag.")
        flags.makeSafe(flag, users.current().actor, reason(reason))
        return ResponseEntity.ok(controls())
    }

    /** One operator lowers a limit alone; raising it is SET_LIMIT maker-checker. */
    override fun lowerLimit(
        idempotencyKey: String,
        name: String,
        lowerLimit: LowerLimit,
    ): ResponseEntity<Controls> {
        val limit = Limit.entries.firstOrNull { it.name == name } ?: throw ApiProblem(HttpStatus.NOT_FOUND, "not-found", "No such limit.")
        val value =
            lowerLimit.value.minor
                .toLongOrNull()
                ?.let(DomainMoney::ofCentimes)
                ?: throw ApiProblem(HttpStatus.BAD_REQUEST, "invalid-request", "The value is not an amount.")
        val current = limits.get(limit)
        if (!value.isPositive || value >= current) {
            throw ApiProblem(
                HttpStatus.BAD_REQUEST,
                "invalid-request",
                "${limit.name} is ${current.toPlainString()} ETB: the new value must be below it and above zero.",
            )
        }
        limits.lower(limit, value, users.current().actor, lowerLimit.reason)
        return ResponseEntity.ok(controls())
    }

    override fun listAlerts(): ResponseEntity<AlertList> =
        ResponseEntity.ok(
            AlertList(
                alerts
                    .open()
                    .sortedByDescending {
                        it.raisedAt
                    }.map(::alert),
            ),
        )

    override fun acknowledgeAlert(
        idempotencyKey: String,
        alertId: UUID,
        decision: Decision,
    ): ResponseEntity<Alert> {
        val note =
            decision.note?.takeIf { it.isNotBlank() }
                ?: throw ApiProblem(HttpStatus.BAD_REQUEST, "malformed", "Acknowledging needs a note.")
        if (alerts.find(alertId).acknowledgedAt != null) {
            throw ApiProblem(HttpStatus.CONFLICT, "already-decided", "The alert is already acknowledged.")
        }
        return ResponseEntity.ok(alert(alerts.acknowledge(alertId, users.current().actor, note)))
    }

    // Devices ----------------------------------------------------------------------------------------------------------

    /** A one-time code for the operator to type into a payment phone; shown once (DEVICE_API.md, "Enrolment"). */
    override fun issueEnrolmentCode(idempotencyKey: String): ResponseEntity<EnrolmentCode> {
        val issued =
            try {
                enrolmentCodes.issue(users.current().actor)
            } catch (e: TooManyEnrolmentCodesException) {
                throw ApiProblem(
                    HttpStatus.CONFLICT,
                    "too-many-enrolment-codes",
                    "You already hold the most unused enrolment codes allowed.",
                )
            }
        return ResponseEntity
            .status(
                HttpStatus.CREATED,
            ).body(EnrolmentCode(issued.code, issued.expiresAt))
    }

    override fun listDevices(): ResponseEntity<DeviceList> =
        ResponseEntity.ok(
            DeviceList(
                reads.devices().map {
                    DeviceListItemsInner(
                        id = it.id,
                        label = it.label,
                        status = DeviceListItemsInner.Status.valueOf(it.status),
                        enrolledAt = it.enrolledAt,
                        ticketValid = it.ticketValid,
                        openCommand = it.openCommand,
                        quarantineReason = it.quarantineReason,
                        lastAttestedAt = it.lastAttestedAt,
                        lastPollAt = it.lastPollAt,
                        assignedWallet = it.assignedWallet,
                    )
                },
            ),
        )

    // Verify.ET -------------------------------------------------------------------------------------------------------

    override fun lookUpReceipt(
        idempotencyKey: String,
        receiptLookupRequest: ReceiptLookupRequest,
    ): ResponseEntity<ReceiptLookup> =
        ResponseEntity.ok(lookup(lookups.lookup(reference(receiptLookupRequest.reference), users.current().actor)))

    override fun pollReceiptLookup(
        idempotencyKey: String,
        lookupId: UUID,
        receiptLookupPoll: ReceiptLookupPoll,
    ): ResponseEntity<ReceiptLookup> =
        ResponseEntity.ok(
            lookup(
                lookups.poll(lookupId, reference(receiptLookupPoll.reference), receiptLookupPoll.requestId, users.current().actor),
            ),
        )

    private fun reason(reason: Reason) =
        reason.reason.trim().takeIf { it.isNotEmpty() } ?: throw ApiProblem(HttpStatus.BAD_REQUEST, "malformed", "A reason is required.")

    private fun reference(value: String) =
        value.takeIf { REFERENCE.matches(it) }
            ?: throw ApiProblem(HttpStatus.BAD_REQUEST, "malformed", "A transaction reference is 6 to 40 upper-case letters and digits.")

    /** A payload the action does not take: handlers check it with `require` and the approval's typed getters. */
    private fun <T> invalidApproval(call: () -> T): T =
        try {
            call()
        } catch (e: IllegalArgumentException) {
            throw ApiProblem(HttpStatus.UNPROCESSABLE_CONTENT, "invalid-approval", e.message ?: "The payload does not fit the action.")
        }

    // Mapping ----------------------------------------------------------------------------------------------------------

    private fun summaries(state: String) =
        ResponseEntity.ok(
            EscrowSummaryList(
                reads.escrowsIn(state).map { summary(escrows.find(it)) },
            ),
        )

    private fun summary(escrow: EscrowView) =
        EscrowSummary(
            escrowId = escrow.id,
            reference = escrow.reference,
            state = escrow.state.name,
            buyerId = escrow.buyerId,
            sellerId = escrow.sellerId,
            amount = money(escrow.amount),
            deposit = money(escrow.settlement.deposit),
            description = escrow.description,
            payoutDestination = escrow.payoutDestination,
            refundDestination = escrow.refundDestination,
        )

    private fun controls() =
        Controls(
            flags = SystemFlag.entries.map { ControlsFlagsInner(it.key, flags.isOn(it), it.safeValue) },
            limits = Limit.entries.map { ControlsLimitsInner(it.name, money(limits.get(it))) },
        )

    private fun events(list: List<DomainAuditEvent>): List<AuditEvent> {
        val names = names(list.map { it.actor })
        return list.map {
            AuditEvent(
                seq = it.seq,
                action = it.action,
                actor = it.actor,
                at = it.occurredAt,
                before = it.beforeState,
                after = it.afterState,
                actorName = names[it.actor],
            )
        }
    }

    /**
     * Who each actor is, as people know them: an operator's username; a customer's chosen name and masked number;
     * `system` or `payment phone` for the rest. An actor nobody can name is left out.
     */
    private fun names(actors: Collection<String>): Map<String, String> {
        val ids =
            actors
                .filter {
                    it.startsWith(
                        "user:",
                    )
                }.associateWith { runCatching { UUID.fromString(it.removePrefix("user:")) }.getOrNull() }
        val found = profiles.ofUsers(ids.values.filterNotNull())
        return actors
            .toSet()
            .mapNotNull { actor ->
                val name =
                    when {
                        actor.startsWith("system:") -> "system"
                        actor.startsWith("device:") -> "payment phone"
                        else ->
                            ids[actor]?.let(found::get)?.let { p ->
                                p.username
                                    ?: listOfNotNull(p.shownName, Profiles.masked(p.phoneNumber), p.telegramId?.let { "Telegram $it" })
                                        .joinToString(" · ")
                                        .ifEmpty { null }
                            }
                    }
                name?.let { actor to it }
            }.toMap()
    }

    private fun approvalList(list: List<DomainApproval>): List<Approval> {
        val names = names(list.flatMap { listOfNotNull(it.requestedBy, it.decidedBy) })
        val devices by lazy { reads.devices().associate { it.id.toString() to it.label } }
        return list.map { approval ->
            val escrowReference =
                (approval.payload["escrowId"] as? String)
                    ?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                    ?.let { runCatching { escrows.find(it).reference }.getOrNull() }
            val deviceLabel = (approval.payload["deviceId"] as? String)?.let { devices[it] }
            approval(approval).copy(
                requestedByName = names[approval.requestedBy],
                decidedByName = approval.decidedBy?.let(names::get),
                escrowReference = escrowReference,
                deviceLabel = deviceLabel,
            )
        }
    }

    private fun approval(approval: DomainApproval) =
        Approval(
            id = approval.id,
            action = approval.action,
            payload = approval.payload.filterValues { it != null }.mapValues { it.value!! },
            reason = approval.reason,
            requestedBy = approval.requestedBy,
            requestedAt = approval.requestedAt,
            status = Approval.Status.valueOf(approval.status.name),
            decidedBy = approval.decidedBy,
            decidedAt = approval.decidedAt,
            decisionNote = approval.decisionNote,
        )

    private fun alert(alert: DomainAlert) =
        Alert(
            id = alert.id,
            kind = alert.kind,
            subject = alert.subject,
            severity = Alert.Severity.valueOf(alert.severity.name),
            message = alert.message,
            raisedAt = alert.raisedAt,
            occurrences = alert.occurrences,
            acknowledgedBy = alert.acknowledgedBy,
            acknowledgedAt = alert.acknowledgedAt,
            note = alert.note,
        )

    private fun lookup(found: et.escrow.payments.ReceiptLookup): ReceiptLookup {
        val recorded =
            found.recorded?.let {
                ReceiptLookupRecorded(
                    it.wallet,
                    money(it.amount),
                    it.recordedBy.name,
                    ReceiptLookupRecorded.Allocation.valueOf(it.allocation.name),
                    it.escrowId,
                )
            }
        return when (val outcome = found.outcome) {
            is VerificationOutcome.Verified ->
                with(outcome.evidence) {
                    ReceiptLookup(
                        found.lookupId,
                        ReceiptLookup.Status.VERIFIED,
                        receipt =
                            ReceiptLookupReceipt(
                                reference = reference,
                                amount = money(amount),
                                transactionTime = transactionTime,
                                receiverAccount = receiverAccount,
                                receiverName = receiverName,
                                senderName = senderName,
                                firstConfirmation = firstConfirmation,
                                receiverMatched = settlementMatch?.matched,
                            ),
                        recorded = recorded,
                    )
                }
            is VerificationOutcome.NotVerified ->
                ReceiptLookup(found.lookupId, ReceiptLookup.Status.NOT_VERIFIED, reason = outcome.reason, recorded = recorded)
            is VerificationOutcome.Queued ->
                ReceiptLookup(
                    found.lookupId,
                    ReceiptLookup.Status.QUEUED,
                    requestId = outcome.requestId,
                    pollAfterSeconds = outcome.pollAfter?.seconds?.toInt(),
                    recorded = recorded,
                )
            is VerificationOutcome.Unavailable ->
                ReceiptLookup(found.lookupId, ReceiptLookup.Status.UNAVAILABLE, reason = outcome.reason, recorded = recorded)
        }
    }

    private fun money(money: DomainMoney) = ApiMoney(money.centimes.toString(), ApiMoney.Currency.ETB)

    /** A phone number with all but its first two and last two digits hidden. */
    private fun masked(number: String) = number.take(2) + "*".repeat((number.length - 4).coerceAtLeast(0)) + number.takeLast(2)

    private companion object {
        val REFERENCE = Regex("^[A-Z0-9]{6,40}$")
        const val RETURNS_SHOWN = 200
        const val SEARCH_MAX = 100
    }
}
