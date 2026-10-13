package et.escrow.ledger

import et.escrow.shared.Ids
import et.escrow.shared.Money
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.sql.Timestamp
import java.time.Instant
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
    /**
     * Opens an account, or returns the existing one with the same code. An existing code with a different type or
     * balance strategy is rejected: both are fixed for the account's lifetime.
     */
    @Transactional
    fun openAccount(
        code: AccountCode,
        type: AccountType,
        balanceStrategy: BalanceStrategy,
    ): LedgerAccount {
        jdbc
            .sql(
                """
                INSERT INTO ledger_accounts (id, code, type, balance_strategy) VALUES (:id, :code, :type, :strategy)
                ON CONFLICT (code) DO NOTHING
                """.trimIndent(),
            ).param("id", ids.next())
            .param("code", code.value)
            .param("type", type.name)
            .param("strategy", balanceStrategy.name)
            .update()
        val account = findAccount(code) ?: error("account $code missing after insert")
        if (account.type != type || account.balanceStrategy != balanceStrategy) {
            throw AccountConflictException(code, "${account.type}/${account.balanceStrategy}", "$type/$balanceStrategy")
        }
        return account
    }

    @Transactional(readOnly = true)
    fun findAccount(code: AccountCode): LedgerAccount? =
        jdbc
            .sql("SELECT id, type, balance_strategy FROM ledger_accounts WHERE code = :code")
            .param("code", code.value)
            .query { rs, _ ->
                LedgerAccount(
                    rs.getObject("id", UUID::class.java),
                    code,
                    AccountType.valueOf(rs.getString("type")),
                    BalanceStrategy.valueOf(rs.getString("balance_strategy")),
                )
            }.optional()
            .orElse(null)

    /** Every account whose code starts with [prefix], e.g. `asset:provider:` for all provider cash. */
    @Transactional(readOnly = true)
    fun accountsWithPrefix(prefix: String): List<LedgerAccount> =
        jdbc
            .sql("SELECT id, code, type, balance_strategy FROM ledger_accounts WHERE starts_with(code, :prefix) ORDER BY code")
            .param("prefix", prefix)
            .query { rs, _ ->
                LedgerAccount(
                    rs.getObject("id", UUID::class.java),
                    AccountCode(rs.getString("code")),
                    AccountType.valueOf(rs.getString("type")),
                    BalanceStrategy.valueOf(rs.getString("balance_strategy")),
                )
            }.list()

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

    /**
     * Balance in the account's normal-side terms: positive means the account holds what its type says it holds.
     *
     * Reads the maintained balance (running row, or snapshot + later entries); it never scans the full history.
     */
    @Transactional(readOnly = true)
    fun balance(code: AccountCode): Money {
        val account = findAccount(code) ?: throw UnknownAccountException(listOf(code))
        return when (account.balanceStrategy) {
            BalanceStrategy.RUNNING ->
                Money.ofCentimes(
                    jdbc
                        .sql("SELECT balance FROM ledger_account_balances WHERE account_id = :account")
                        .param("account", account.id)
                        .query(Long::class.java)
                        .optional()
                        .orElse(0L),
                )
            BalanceStrategy.SNAPSHOT -> normalSide(account, snapshotDebitMinusCredit(account.id))
        }
    }

    /**
     * Balance as it stood at [at], in normal-side terms: the entries of transactions that began at or before [at]. For
     * reconciling against an observation made at [at]. Nothing reaches a wallet's ledger account before it happened in
     * the wallet, so an entry dated after [at] cannot explain what was observed at [at].
     *
     * Starts from the latest snapshot taken by [at] and corrects it both ways, so the result is exact whichever
     * snapshot is used: entries the snapshot covers but that are dated after [at] are taken out, later entries dated by
     * [at] are added.
     */
    @Transactional(readOnly = true)
    fun balanceAsOf(
        code: AccountCode,
        at: Instant,
    ): Money {
        val account = findAccount(code) ?: throw UnknownAccountException(listOf(code))
        val debitMinusCredit =
            jdbc
                .sql(
                    """
                    WITH base AS (
                        SELECT through_seq, debit_minus_credit FROM ledger_balance_snapshots
                        WHERE account_id = :account AND created_at <= :at ORDER BY through_seq DESC LIMIT 1
                    )
                    SELECT coalesce((SELECT debit_minus_credit FROM base), 0)
                         - coalesce((SELECT sum(CASE side WHEN 'DEBIT' THEN amount ELSE -amount END) FROM ledger_entries
                                     WHERE account_id = :account AND seq <= coalesce((SELECT through_seq FROM base), 0)
                                       AND created_at > :at), 0)
                         + coalesce((SELECT sum(CASE side WHEN 'DEBIT' THEN amount ELSE -amount END) FROM ledger_entries
                                     WHERE account_id = :account AND seq > coalesce((SELECT through_seq FROM base), 0)
                                       AND created_at <= :at), 0)
                    """.trimIndent(),
                ).param("account", account.id)
                .param("at", Timestamp.from(at))
                .query(BigDecimal::class.java)
                .single()
                .longValueExact()
        return normalSide(account, debitMinusCredit)
    }

    /**
     * Records a snapshot for every SNAPSHOT account that has entries since its last one.
     *
     * Takes a SHARE lock on `ledger_entries` for the duration: it waits for in-flight postings to commit and holds
     * new ones briefly, so every entry up to the recorded sequence is committed and none can appear below it later.
     * Gives up after [lockTimeoutMillis] rather than stall postings; the next run catches up. Returns accounts snapshotted.
     */
    @Transactional
    fun snapshotBalances(lockTimeoutMillis: Long = 2_000): Int {
        jdbc
            .sql("SELECT set_config('lock_timeout', :timeout, true)")
            .param("timeout", "${lockTimeoutMillis}ms")
            .query()
            .singleValue()
        jdbc.sql("LOCK TABLE ledger_entries IN SHARE MODE").update()
        val through =
            jdbc
                .sql("SELECT coalesce(max(seq), 0) FROM ledger_entries")
                .query(Long::class.java)
                .single()
        if (through == 0L) return 0
        return jdbc
            .sql(
                """
                INSERT INTO ledger_balance_snapshots (account_id, through_seq, debit_minus_credit)
                SELECT a.id, :through, coalesce(prev.debit_minus_credit, 0) + sum(CASE e.side WHEN 'DEBIT' THEN e.amount ELSE -e.amount END)
                FROM ledger_accounts a
                LEFT JOIN LATERAL (
                    SELECT s.through_seq, s.debit_minus_credit FROM ledger_balance_snapshots s
                    WHERE s.account_id = a.id ORDER BY s.through_seq DESC LIMIT 1
                ) prev ON true
                JOIN ledger_entries e ON e.account_id = a.id AND e.seq > coalesce(prev.through_seq, 0) AND e.seq <= :through
                WHERE a.balance_strategy = 'SNAPSHOT'
                GROUP BY a.id, prev.debit_minus_credit
                """.trimIndent(),
            ).param("through", through)
            .update()
    }

    /**
     * Recomputes every account's balance from its full entry history and reports any that disagree with the
     * maintained balance. An empty list is the expected result; anything else is a ledger defect.
     */
    @Transactional(readOnly = true)
    fun auditBalances(): List<BalanceMismatch> =
        jdbc
            .sql("SELECT id, code, type, balance_strategy FROM ledger_accounts ORDER BY code")
            .query { rs, _ ->
                LedgerAccount(
                    rs.getObject("id", UUID::class.java),
                    AccountCode(rs.getString("code")),
                    AccountType.valueOf(rs.getString("type")),
                    BalanceStrategy.valueOf(rs.getString("balance_strategy")),
                )
            }.list()
            .mapNotNull { account ->
                val maintained = balance(account.code)
                val recomputed = normalSide(account, fullDebitMinusCredit(account.id))
                if (maintained == recomputed) null else BalanceMismatch(account.code, maintained, recomputed)
            }

    private fun snapshotDebitMinusCredit(account: UUID): Long =
        jdbc
            .sql(
                """
                WITH latest AS (
                    SELECT through_seq, debit_minus_credit FROM ledger_balance_snapshots
                    WHERE account_id = :account ORDER BY through_seq DESC LIMIT 1
                )
                SELECT coalesce((SELECT debit_minus_credit FROM latest), 0)
                     + coalesce((SELECT sum(CASE side WHEN 'DEBIT' THEN amount ELSE -amount END) FROM ledger_entries
                                 WHERE account_id = :account AND seq > coalesce((SELECT through_seq FROM latest), 0)), 0)
                """.trimIndent(),
            ).param("account", account)
            .query(BigDecimal::class.java)
            .single()
            .longValueExact()

    private fun fullDebitMinusCredit(account: UUID): Long =
        jdbc
            .sql(
                "SELECT coalesce(sum(CASE side WHEN 'DEBIT' THEN amount ELSE -amount END), 0) FROM ledger_entries WHERE account_id = :account",
            ).param("account", account)
            .query(BigDecimal::class.java)
            .single()
            .longValueExact()

    private fun normalSide(
        account: LedgerAccount,
        debitMinusCredit: Long,
    ): Money = Money.ofCentimes(if (account.type.normalSide == Side.DEBIT) debitMinusCredit else Math.negateExact(debitMinusCredit))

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
