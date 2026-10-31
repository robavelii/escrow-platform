package et.escrow.api

import et.escrow.shared.Money
import org.springframework.beans.factory.annotation.Value
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.UUID

/**
 * Read models for the operator console (roadmap 4.4): read-only queries across modules, so the queues can be listed in
 * one call each. Nothing here writes; every operator action goes through a domain service instead.
 */
@Component
@Transactional(readOnly = true)
class AdminReads(
    private val jdbc: JdbcClient,
    @param:Value("\${payments.telebirr.wallet-id:}") private val walletId: String,
    @param:Value("\${payments.telebirr.wallet-msisdn:}") private val walletNumber: String,
) {
    data class QueueCounts(
        val payoutsUnknown: Int,
        val depositReview: Int,
        val disputes: Int,
        val unallocatedReceipts: Int,
        val returns: Int,
    )

    data class WalletHealth(
        val wallet: String,
        val number: String?,
        val balance: Money?,
        val observedAt: Instant?,
        val reconciliation: String?,
        val difference: Money?,
        val reconciledAt: Instant?,
    )

    data class UnknownPayout(
        val intentId: UUID,
        val escrowId: UUID,
        val escrowReference: String?,
        val kind: String,
        val amount: Money,
        val provider: String,
        val status: String,
        val providerReference: String?,
        val submittedAt: Instant?,
    )

    data class Receipt(
        val transactionId: String,
        val wallet: String,
        val amount: Money,
        val recordedBy: String,
        val recordedAt: Instant,
    )

    data class LedgerEntry(
        val at: Instant,
        val kind: String,
        val account: String,
        val side: String,
        val amount: Money,
    )

    data class DeviceHealth(
        val id: UUID,
        val label: String,
        val status: String,
        val quarantineReason: String?,
        val enrolledAt: Instant,
        val lastAttestedAt: Instant?,
        val lastPollAt: Instant?,
        val ticketValid: Boolean,
        val assignedWallet: String?,
        val openCommand: Boolean,
    )

    fun unknownPayouts(): List<UnknownPayout> =
        jdbc
            .sql(
                """
                SELECT p.*, e.reference AS escrow_reference
                FROM payment_intents p LEFT JOIN escrows e ON e.id = p.escrow_id
                WHERE p.status = 'UNKNOWN' AND p.kind <> 'RETURN'
                ORDER BY p.updated_at
                LIMIT $LIMIT
                """.trimIndent(),
            ).query { rs, _ ->
                UnknownPayout(
                    rs.getObject("id", UUID::class.java),
                    rs.getObject("escrow_id", UUID::class.java),
                    rs.getString("escrow_reference"),
                    rs.getString("kind"),
                    Money.ofCentimes(rs.getLong("amount")),
                    rs.getString("provider"),
                    rs.getString("status"),
                    rs.getString("provider_reference"),
                    rs.getTimestamp("submitted_at")?.toInstant(),
                )
            }.list()

    /** The escrows in [state], the longest waiting first. */
    fun escrowsIn(state: String): List<UUID> =
        jdbc
            .sql("SELECT id FROM escrows WHERE state = :state ORDER BY updated_at LIMIT $LIMIT")
            .param("state", state)
            .query(UUID::class.java)
            .list()
            .filterNotNull()

    /** The escrows [search] matches, in any of [states] (all when empty), newest first. */
    fun searchEscrows(
        search: EscrowSearch,
        states: Collection<String>,
        limit: Int,
    ): List<UUID> =
        jdbc
            .sql(
                """
                SELECT e.id FROM escrows e JOIN agreements a ON a.id = e.agreement_id
                WHERE (:anyState OR e.state IN (:states))
                  AND (:everything
                       OR e.id = :id
                       OR e.reference = :reference
                       OR a.payout_destination = :destination OR a.refund_destination = :destination
                       OR e.id IN (SELECT r.escrow_id FROM telebirr_receipts r
                                   WHERE r.transaction_id = :transaction AND r.escrow_id IS NOT NULL)
                       OR a.description ILIKE :words)
                ORDER BY e.id DESC
                LIMIT :limit
                """.trimIndent(),
            ).param("anyState", states.isEmpty())
            // A reading that does not apply gets a value nothing has, so every parameter keeps its type.
            .param("states", states.ifEmpty { listOf("") })
            .param("everything", search.everything)
            .param("id", search.id ?: UUID(0, 0))
            .param("reference", search.reference ?: "")
            .param("destination", search.destination ?: "")
            .param("transaction", search.transactionId ?: "")
            .param("words", search.words ?: "")
            .param("limit", limit)
            .query(UUID::class.java)
            .list()
            .filterNotNull()

    /** How many items wait in each work queue, as the queue endpoints list them. */
    fun queueCounts(): QueueCounts =
        jdbc
            .sql(
                """
                SELECT (SELECT count(*) FROM payment_intents WHERE status = 'UNKNOWN' AND kind <> 'RETURN') AS payouts_unknown,
                       (SELECT count(*) FROM escrows WHERE state = 'DEPOSIT_REVIEW') AS deposit_review,
                       (SELECT count(*) FROM escrows WHERE state = 'DISPUTED') AS disputes,
                       (SELECT count(*) FROM telebirr_receipts WHERE allocation = 'UNALLOCATED') AS unallocated,
                       (SELECT count(*) FROM payment_intents WHERE kind = 'RETURN' AND status IN ('PENDING', 'SUBMITTED', 'UNKNOWN')) AS returns
                """.trimIndent(),
            ).query { rs, _ ->
                QueueCounts(
                    rs.getInt("payouts_unknown"),
                    rs.getInt("deposit_review"),
                    rs.getInt("disputes"),
                    rs.getInt("unallocated"),
                    rs.getInt("returns"),
                )
            }.single()

    /** Pending approvals someone other than [actor] requested: the ones [actor] can decide. */
    fun approvalsWaitingFor(actor: String): Int =
        jdbc
            .sql("SELECT count(*) FROM approval_requests WHERE status = 'PENDING' AND requested_by <> :actor")
            .param("actor", actor)
            .query(Int::class.java)
            .single()

    fun openAlerts(): Int = jdbc.sql("SELECT count(*) FROM ops_alerts WHERE acknowledged_at IS NULL").query(Int::class.java).single()

    /** Each wallet's latest balance observation and latest reconciliation: the configured wallet, and any other seen. */
    fun wallets(): List<WalletHealth> {
        val observed =
            jdbc
                .sql(
                    "SELECT DISTINCT ON (wallet) wallet, balance, observed_at FROM wallet_balance_observations ORDER BY wallet, observed_at DESC",
                ).query { rs, _ ->
                    rs.getString("wallet") to
                        (Money.ofCentimes(rs.getLong("balance")) to rs.getTimestamp("observed_at").toInstant())
                }.list()
                .toMap()
        val reconciled =
            jdbc
                .sql("SELECT DISTINCT ON (wallet) wallet, status, difference, run_at FROM wallet_reconciliations ORDER BY wallet, id DESC")
                .query { rs, _ ->
                    rs.getString("wallet") to
                        Triple(
                            rs.getString("status"),
                            rs.getObject("difference")?.let {
                                Money.ofCentimes((it as Number).toLong())
                            },
                            rs.getTimestamp("run_at").toInstant(),
                        )
                }.list()
                .toMap()
        return (listOfNotNull(walletId.ifBlank { null }) + observed.keys + reconciled.keys).distinct().map { wallet ->
            WalletHealth(
                wallet = wallet,
                number = walletNumber.ifBlank { null }?.takeIf { wallet == walletId },
                balance = observed[wallet]?.first,
                observedAt = observed[wallet]?.second,
                reconciliation = reconciled[wallet]?.first,
                difference = reconciled[wallet]?.second,
                reconciledAt = reconciled[wallet]?.third,
            )
        }
    }

    fun unallocatedReceipts(): List<Receipt> =
        jdbc
            .sql("SELECT * FROM telebirr_receipts WHERE allocation = 'UNALLOCATED' ORDER BY recorded_at LIMIT $LIMIT")
            .query { rs, _ ->
                Receipt(
                    rs.getString("transaction_id"),
                    rs.getString("wallet"),
                    Money.ofCentimes(rs.getLong("amount")),
                    rs.getString("recorded_by"),
                    rs.getTimestamp("recorded_at").toInstant(),
                )
            }.list()

    fun ledger(escrowId: UUID): List<LedgerEntry> =
        jdbc
            .sql(
                """
                SELECT t.created_at, t.kind, a.code, e.side, e.amount
                FROM ledger_entries e
                JOIN ledger_transactions t ON t.id = e.transaction_id
                JOIN ledger_accounts a ON a.id = e.account_id
                WHERE t.escrow_id = :escrow
                ORDER BY e.created_at, t.id, e.side DESC, a.code
                """.trimIndent(),
            ).param("escrow", escrowId)
            .query { rs, _ ->
                LedgerEntry(
                    rs.getTimestamp("created_at").toInstant(),
                    rs.getString("kind"),
                    rs.getString("code"),
                    rs.getString("side"),
                    Money.ofCentimes(rs.getLong("amount")),
                )
            }.list()

    fun devices(): List<DeviceHealth> =
        jdbc
            .sql(
                """
                SELECT d.id, d.label, d.status, d.quarantine_reason, d.enrolled_at, d.last_attested_at, h.last_poll_at,
                       device_has_valid_ticket(d.id) AS ticket_valid,
                       (SELECT a.wallet FROM payout_device_assignments a
                        WHERE a.device_id = d.id
                          AND a.seq = (SELECT max(b.seq) FROM payout_device_assignments b WHERE b.wallet = a.wallet)
                        LIMIT 1) AS assigned_wallet,
                       EXISTS (SELECT 1 FROM device_commands c
                               WHERE c.device_id = d.id AND c.state IN ('QUEUED', 'DELIVERED') AND c.result_status IS NULL)
                           AS open_command
                FROM devices d LEFT JOIN device_heartbeats h ON h.device_id = d.id
                ORDER BY d.enrolled_at DESC
                """.trimIndent(),
            ).query { rs, _ ->
                DeviceHealth(
                    rs.getObject("id", UUID::class.java),
                    rs.getString("label"),
                    rs.getString("status"),
                    rs.getString("quarantine_reason"),
                    rs.getTimestamp("enrolled_at").toInstant(),
                    rs.getTimestamp("last_attested_at")?.toInstant(),
                    rs.getTimestamp("last_poll_at")?.toInstant(),
                    rs.getBoolean("ticket_valid"),
                    rs.getString("assigned_wallet"),
                    rs.getBoolean("open_command"),
                )
            }.list()

    private companion object {
        const val LIMIT = 500
    }
}
