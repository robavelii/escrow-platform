package et.escrow.payments

import et.escrow.ledger.AccountCode
import et.escrow.ledger.AccountType
import et.escrow.ledger.BalanceStrategy
import et.escrow.ledger.LedgerService
import et.escrow.shared.Money
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

enum class ReceiptSource { DEVICE, REFERENCE, OPERATOR }

/** RETURN: being sent back to its payer, or sent back. */
enum class ReceiptAllocation { ESCROW, UNALLOCATED, RETURN }

/** A Telebirr transaction the ledger has recorded as money into one of our wallets. */
data class RecordedReceipt(
    val transactionId: String,
    val wallet: String,
    val amount: Money,
    val recordedBy: ReceiptSource,
    val allocation: ReceiptAllocation,
    val escrowId: UUID?,
)

/**
 * The register of Telebirr transactions recorded in the ledger, shared by deposit-by-reference and the device path.
 * Each path claims a transaction here before it posts, in the same transaction, so the same money is never recorded
 * twice. A receipt recorded as unallocated (money that arrived but fit no escrow) can later be allocated to an escrow
 * once; an allocated one never moves again.
 */
@Component
class TelebirrReceipts(
    private val jdbc: JdbcClient,
    private val ledger: LedgerService,
) {
    /** The receipt for [transactionId], row-locked until the caller's transaction ends; null if none is recorded. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun lock(transactionId: String): RecordedReceipt? = read(transactionId, "FOR UPDATE")

    /** The receipt for [transactionId], unlocked; null if none is recorded. */
    @Transactional(readOnly = true)
    fun find(transactionId: String): RecordedReceipt? = read(transactionId, "")

    private fun read(
        transactionId: String,
        lock: String,
    ): RecordedReceipt? =
        jdbc
            .sql("SELECT * FROM telebirr_receipts WHERE transaction_id = :txn $lock")
            .param("txn", transactionId)
            .query { rs, _ ->
                RecordedReceipt(
                    rs.getString("transaction_id"),
                    rs.getString("wallet"),
                    Money.ofCentimes(rs.getLong("amount")),
                    ReceiptSource.valueOf(rs.getString("recorded_by")),
                    ReceiptAllocation.valueOf(rs.getString("allocation")),
                    rs.getObject("escrow_id", UUID::class.java),
                )
            }.optional()
            .orElse(null)

    /**
     * Claims [transactionId] for recording. False when it is already recorded, by anyone: the caller must not post. A
     * concurrent claim of the same transaction waits for the first to commit or roll back.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun claim(
        transactionId: String,
        wallet: String,
        amount: Money,
        source: ReceiptSource,
        escrowId: UUID?,
    ): Boolean =
        jdbc
            .sql(
                """
                INSERT INTO telebirr_receipts (transaction_id, wallet, amount, recorded_by, allocation, escrow_id)
                VALUES (:txn, :wallet, :amount, :source, :allocation, :escrow)
                ON CONFLICT (transaction_id) DO NOTHING
                """.trimIndent(),
            ).param("txn", transactionId)
            .param("wallet", wallet)
            .param("amount", amount.centimes)
            .param("source", source.name)
            .param("allocation", if (escrowId != null) ReceiptAllocation.ESCROW.name else ReceiptAllocation.UNALLOCATED.name)
            .param("escrow", escrowId)
            .update() == 1

    /** Allocates an unallocated receipt to [escrowId]. False when it was not unallocated. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun allocate(
        transactionId: String,
        escrowId: UUID,
    ): Boolean =
        jdbc
            .sql(
                "UPDATE telebirr_receipts SET allocation = 'ESCROW', escrow_id = :escrow WHERE transaction_id = :txn AND allocation = 'UNALLOCATED'",
            ).param("escrow", escrowId)
            .param("txn", transactionId)
            .update() == 1

    fun exists(transactionId: String): Boolean =
        jdbc
            .sql("SELECT count(*) FROM telebirr_receipts WHERE transaction_id = :txn")
            .param("txn", transactionId)
            .query(Long::class.java)
            .single() > 0

    /** The wallet's cash at Telebirr. */
    fun cash(wallet: String) = open("asset:provider:telebirr:$wallet", AccountType.ASSET)

    /** Money that reached the wallet but is not yet attributed to an escrow. */
    fun unallocated(wallet: String) = open("liability:unallocated_receipts:telebirr:$wallet", AccountType.LIABILITY)

    /** The centimes the platform absorbs so that each waiting escrow's device deposit amount is unique. */
    fun matchingCost(wallet: String) = open("expense:deposit_matching:telebirr:$wallet", AccountType.EXPENSE)

    private fun open(
        code: String,
        type: AccountType,
    ) = AccountCode(code).also { ledger.openAccount(it, type, BalanceStrategy.SNAPSHOT) }
}
