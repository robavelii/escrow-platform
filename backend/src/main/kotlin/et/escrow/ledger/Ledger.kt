package et.escrow.ledger

import et.escrow.shared.Money
import et.escrow.shared.sum
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

enum class Side { DEBIT, CREDIT }

/**
 * The side on which an account's balance is reported as positive.
 *
 * CLEARING is credit-normal: payouts in flight are credited to it on submission and debited on confirmation,
 * so a positive balance is "money submitted but not yet confirmed".
 */
enum class AccountType(
    val normalSide: Side,
) {
    ASSET(Side.DEBIT),
    EXPENSE(Side.DEBIT),
    LIABILITY(Side.CREDIT),
    REVENUE(Side.CREDIT),
    EQUITY(Side.CREDIT),
    CLEARING(Side.CREDIT),
}

/**
 * How an account's balance is kept.
 *
 * [RUNNING]: a balance row the database updates on every entry. Use for low-contention accounts (one per escrow).
 * [SNAPSHOT]: latest snapshot plus later entries. Use for accounts touched by most transactions (provider cash,
 * fees, clearing) so they never become a single row every transaction must lock.
 */
enum class BalanceStrategy { RUNNING, SNAPSHOT }

/** Hierarchical account code such as `liability:escrow:<id>:buyer`. */
@JvmInline
value class AccountCode(
    val value: String,
) {
    init {
        require(PATTERN.matches(value)) { "invalid account code: '$value'" }
    }

    override fun toString() = value

    private companion object {
        val PATTERN = Regex("^[a-z][a-z_]*(:[a-z0-9][a-z0-9_-]*)+$")
    }
}

data class LedgerAccount(
    val id: UUID,
    val code: AccountCode,
    val type: AccountType,
    val balanceStrategy: BalanceStrategy,
)

/** An account whose maintained balance disagrees with the sum of its entries. Must never happen. */
data class BalanceMismatch(
    val code: AccountCode,
    val maintained: Money,
    val recomputed: Money,
)

data class Posting(
    val account: AccountCode,
    val side: Side,
    val amount: Money,
) {
    init {
        require(amount.isPositive) { "posting amount must be positive, was $amount" }
    }

    companion object {
        fun debit(
            account: AccountCode,
            amount: Money,
        ) = Posting(account, Side.DEBIT, amount)

        fun credit(
            account: AccountCode,
            amount: Money,
        ) = Posting(account, Side.CREDIT, amount)
    }
}

/**
 * A balanced set of postings recorded atomically. [idempotencyKey] makes retries safe: posting the same
 * request twice records it once, and reusing a key for different contents is rejected.
 */
data class JournalRequest(
    val idempotencyKey: String,
    val kind: String,
    val postings: List<Posting>,
    val escrowId: UUID? = null,
    val description: String? = null,
) {
    init {
        require(idempotencyKey.length in 1..200) { "idempotency key must be 1..200 characters" }
        require(KIND.matches(kind)) { "kind must be UPPER_SNAKE_CASE, was '$kind'" }
        require(postings.size >= 2) { "a journal transaction needs at least two postings" }
        val debits = postings.filter { it.side == Side.DEBIT }.map { it.amount }.sum()
        val credits = postings.filter { it.side == Side.CREDIT }.map { it.amount }.sum()
        if (debits != credits) throw UnbalancedTransactionException(debits, credits)
    }

    /** Stable hash of everything that defines the transaction's effect; posting order does not matter. */
    internal fun fingerprint(): String {
        val canonical =
            buildString {
                append(kind).append('|').append(escrowId ?: "-")
                postings
                    .map { "${it.account.value}/${it.side}/${it.amount.centimes}" }
                    .sorted()
                    .forEach { append('|').append(it) }
            }
        return MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    private companion object {
        val KIND = Regex("^[A-Z][A-Z_]*$")
    }
}

data class PostedTransaction(
    val id: UUID,
    val idempotencyKey: String,
    val createdAt: Instant,
    /** True when this call matched an already-recorded transaction and recorded nothing new. */
    val replayed: Boolean,
)

open class LedgerException(
    message: String,
) : RuntimeException(message)

class UnbalancedTransactionException(
    debits: Money,
    credits: Money,
) : LedgerException("unbalanced transaction: debits $debits, credits $credits")

class UnknownAccountException(
    codes: Collection<AccountCode>,
) : LedgerException("unknown ledger accounts: ${codes.joinToString()}")

class IdempotencyConflictException(
    key: String,
) : LedgerException("idempotency key '$key' was already used for a different transaction")

class AccountConflictException(
    code: AccountCode,
    existing: String,
    requested: String,
) : LedgerException("account $code already exists as $existing, not $requested")
