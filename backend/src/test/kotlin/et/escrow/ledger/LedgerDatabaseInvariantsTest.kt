package et.escrow.ledger

import et.escrow.TestcontainersConfiguration
import et.escrow.shared.Ids
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFails

/**
 * Proves the database itself rejects corrupt ledger data, bypassing [LedgerService] entirely.
 * If application validation ever has a bug, these constraints are what keep the books correct.
 */
@SpringBootTest
@Import(TestcontainersConfiguration::class)
class LedgerDatabaseInvariantsTest
    @Autowired
    constructor(
        private val jdbc: JdbcClient,
        private val tx: TransactionTemplate,
        private val ledger: LedgerService,
    ) {
        private val scope = Ids.newId().toString().takeLast(12)
        private lateinit var debitAccount: UUID
        private lateinit var creditAccount: UUID

        @BeforeEach
        fun accounts() {
            debitAccount = ledger.openAccount(AccountCode("asset:raw:$scope"), AccountType.ASSET, BalanceStrategy.SNAPSHOT).id
            creditAccount = ledger.openAccount(AccountCode("liability:raw:$scope"), AccountType.LIABILITY, BalanceStrategy.RUNNING).id
        }

        private fun insertTransaction(): UUID {
            val id = Ids.newId()
            jdbc
                .sql("INSERT INTO ledger_transactions (id, idempotency_key, request_hash, kind) VALUES (:id, :key, :hash, 'TEST')")
                .param("id", id)
                .param("key", "raw-$id")
                .param("hash", "0".repeat(64))
                .update()
            return id
        }

        private fun insertEntry(
            txn: UUID,
            account: UUID,
            side: String,
            amount: Long,
        ) = jdbc
            .sql("INSERT INTO ledger_entries (id, transaction_id, account_id, side, amount) VALUES (:id, :txn, :account, :side, :amount)")
            .param("id", Ids.newId())
            .param("txn", txn)
            .param("account", account)
            .param("side", side)
            .param("amount", amount)
            .update()

        private fun balancedTransaction(amount: Long = 100): UUID =
            tx.execute {
                insertTransaction().also {
                    insertEntry(it, debitAccount, "DEBIT", amount)
                    insertEntry(it, creditAccount, "CREDIT", amount)
                }
            }

        private fun assertRejected(
            expectedMessage: String,
            block: () -> Unit,
        ) {
            val error = assertFails { tx.executeWithoutResult { block() } }
            val messages = generateSequence(error) { it.cause }.mapNotNull { it.message }.joinToString(" | ")
            assertContains(messages, expectedMessage)
        }

        private fun count(table: String) = jdbc.sql("SELECT count(*) FROM $table").query(Long::class.java).single()

        @Test
        fun `a balanced transaction commits`() {
            val txn = balancedTransaction()
            assertEquals(
                2,
                jdbc
                    .sql("SELECT count(*) FROM ledger_entries WHERE transaction_id = :t")
                    .param("t", txn)
                    .query(Long::class.java)
                    .single(),
            )
        }

        @Test
        fun `an unbalanced transaction fails at commit and leaves nothing behind`() {
            val before = count("ledger_entries")
            assertRejected("unbalanced") {
                val txn = insertTransaction()
                insertEntry(txn, debitAccount, "DEBIT", 100)
                insertEntry(txn, creditAccount, "CREDIT", 99)
            }
            assertEquals(before, count("ledger_entries"))
        }

        @Test
        fun `a transaction with no entries or a single entry fails at commit`() {
            assertRejected("at least 2 are required") { insertTransaction() }
            assertRejected("at least 2 are required") { insertEntry(insertTransaction(), debitAccount, "DEBIT", 100) }
        }

        @Test
        fun `appending to an already committed transaction cannot unbalance it`() {
            val txn = balancedTransaction()
            assertRejected("unbalanced") { insertEntry(txn, debitAccount, "DEBIT", 1) }
        }

        @Test
        fun `entries, transactions and accounts cannot be updated, deleted or truncated`() {
            val txn = balancedTransaction()
            assertRejected(
                "append-only",
            ) { jdbc.sql("UPDATE ledger_entries SET amount = 1 WHERE transaction_id = :t").param("t", txn).update() }
            assertRejected("append-only") { jdbc.sql("DELETE FROM ledger_entries WHERE transaction_id = :t").param("t", txn).update() }
            assertRejected(
                "append-only",
            ) { jdbc.sql("UPDATE ledger_transactions SET kind = 'OTHER' WHERE id = :t").param("t", txn).update() }
            assertRejected("append-only") { jdbc.sql("DELETE FROM ledger_transactions WHERE id = :t").param("t", txn).update() }
            assertRejected(
                "append-only",
            ) { jdbc.sql("UPDATE ledger_accounts SET type = 'EQUITY' WHERE id = :a").param("a", debitAccount).update() }
            assertRejected("append-only") { jdbc.sql("DELETE FROM ledger_accounts WHERE id = :a").param("a", debitAccount).update() }
            for (table in listOf("ledger_entries", "ledger_transactions", "ledger_accounts")) {
                assertRejected("append-only") { jdbc.sql("TRUNCATE $table CASCADE").update() }
            }
        }

        @Test
        fun `amounts must be positive and currency must be ETB`() {
            assertRejected("check constraint") {
                val txn = insertTransaction()
                insertEntry(txn, debitAccount, "DEBIT", 0)
            }
            assertRejected("check constraint") {
                jdbc
                    .sql("INSERT INTO ledger_accounts (id, code, type, currency) VALUES (:id, :code, 'ASSET', 'USD')")
                    .param("id", Ids.newId())
                    .param("code", "asset:usd:$scope")
                    .update()
            }
        }

        @Test
        fun `idempotency keys are unique`() {
            val txn = balancedTransaction()
            val key =
                jdbc
                    .sql(
                        "SELECT idempotency_key FROM ledger_transactions WHERE id = :t",
                    ).param("t", txn)
                    .query(String::class.java)
                    .single()
            assertRejected("duplicate key") {
                jdbc
                    .sql("INSERT INTO ledger_transactions (id, idempotency_key, request_hash, kind) VALUES (:id, :key, :hash, 'TEST')")
                    .param("id", Ids.newId())
                    .param("key", key)
                    .param("hash", "0".repeat(64))
                    .update()
            }
        }
    }
