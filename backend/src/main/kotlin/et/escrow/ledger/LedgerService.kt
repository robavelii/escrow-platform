package et.escrow.ledger

import et.escrow.shared.Ids
import et.escrow.shared.Money
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.sql.Timestamp
import java.util.UUID

/**
 * The only writer of the ledger. Validation here gives clear errors; the database independently enforces the
 * same invariants (balance at commit, append-only, positive amounts), so a bug here cannot corrupt the books.
 */
@Service
class LedgerService(
    private val jdbc: JdbcClient,
    private val ids: Ids,
) {
    /** Opens an account, or returns the existing one with the same code. A different type for an existing code is rejected. */
    @Transactional
    fun openAccount(
        code: AccountCode,
        type: AccountType,
    ): LedgerAccount {
        jdbc
            .sql("INSERT INTO ledger_accounts (id, code, type) VALUES (:id, :code, :type) ON CONFLICT (code) DO NOTHING")
            .param("id", ids.next())
            .param("code", code.value)
            .param("type", type.name)
            .update()
        val account = findAccount(code) ?: error("account $code missing after insert")
        if (account.type != type) throw AccountTypeConflictException(code, account.type, type)
        return account
    }

    @Transactional(readOnly = true)
    fun findAccount(code: AccountCode): LedgerAccount? =
        jdbc
            .sql("SELECT id, code, type FROM ledger_accounts WHERE code = :code")
            .param("code", code.value)
            .query { rs, _ -> LedgerAccount(rs.getObject("id", UUID::class.java), code, AccountType.valueOf(rs.getString("type"))) }
            .optional()
            .orElse(null)

    /**
     * Records [request] atomically, or returns the transaction already recorded under its idempotency key.
     *
     * Concurrent calls with the same key are safe: the unique key makes all but one wait and then replay.
     */
    @Transactional
    fun post(request: JournalRequest): PostedTransaction {
        val accounts = resolveAccounts(request.postings.map { it.account }.toSet())
        val fingerprint = request.fingerprint()
        val id = ids.next()

        val inserted =
            jdbc
                .sql(
                    """
                    INSERT INTO ledger_transactions (id, idempotency_key, request_hash, kind, escrow_id, description)
                    VALUES (:id, :key, :hash, :kind, :escrowId, :description)
                    ON CONFLICT (idempotency_key) DO NOTHING
                    """.trimIndent(),
                ).param("id", id)
                .param("key", request.idempotencyKey)
                .param("hash", fingerprint)
                .param("kind", request.kind)
                .param("escrowId", request.escrowId)
                .param("description", request.description)
                .update()

        if (inserted == 0) return replay(request.idempotencyKey, fingerprint)

        for (posting in request.postings) {
            jdbc
                .sql(
                    "INSERT INTO ledger_entries (id, transaction_id, account_id, side, amount) VALUES (:id, :txn, :account, :side, :amount)",
                ).param("id", ids.next())
                .param("txn", id)
                .param("account", accounts.getValue(posting.account))
                .param("side", posting.side.name)
                .param("amount", posting.amount.centimes)
                .update()
        }
        val createdAt =
            jdbc
                .sql("SELECT created_at FROM ledger_transactions WHERE id = :id")
                .param("id", id)
                .query(Timestamp::class.java)
                .single()
                .toInstant()
        return PostedTransaction(id, request.idempotencyKey, createdAt, replayed = false)
    }

    /** Balance in the account's normal-side terms: positive means the account holds what its type says it holds. */
    @Transactional(readOnly = true)
    fun balance(code: AccountCode): Money {
        val account = findAccount(code) ?: throw UnknownAccountException(listOf(code))
        val debitMinusCredit =
            jdbc
                .sql(
                    """
                    SELECT coalesce(sum(CASE side WHEN 'DEBIT' THEN amount ELSE -amount END), 0)
                    FROM ledger_entries WHERE account_id = :account
                    """.trimIndent(),
                ).param("account", account.id)
                .query(BigDecimal::class.java)
                .single()
                .longValueExact()
        val signed = if (account.type.normalSide == Side.DEBIT) debitMinusCredit else Math.negateExact(debitMinusCredit)
        return Money.ofCentimes(signed)
    }

    private fun resolveAccounts(codes: Set<AccountCode>): Map<AccountCode, UUID> {
        val found =
            jdbc
                .sql("SELECT code, id FROM ledger_accounts WHERE code IN (:codes)")
                .param("codes", codes.map { it.value })
                .query { rs, _ -> AccountCode(rs.getString("code")) to rs.getObject("id", UUID::class.java) }
                .list()
                .toMap()
        val missing = codes - found.keys
        if (missing.isNotEmpty()) throw UnknownAccountException(missing.sortedBy { it.value })
        return found
    }

    private fun replay(
        key: String,
        fingerprint: String,
    ): PostedTransaction =
        jdbc
            .sql("SELECT id, request_hash, created_at FROM ledger_transactions WHERE idempotency_key = :key")
            .param("key", key)
            .query { rs, _ ->
                if (rs.getString("request_hash") != fingerprint) throw IdempotencyConflictException(key)
                PostedTransaction(
                    rs.getObject("id", UUID::class.java),
                    key,
                    rs.getTimestamp("created_at").toInstant(),
                    replayed = true,
                )
            }.single()
}
