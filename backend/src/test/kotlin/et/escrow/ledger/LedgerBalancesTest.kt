package et.escrow.ledger

import et.escrow.TestcontainersConfiguration
import et.escrow.shared.Ids
import et.escrow.shared.Money
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

@SpringBootTest(properties = ["ledger.snapshots.enabled=false"])
@Import(TestcontainersConfiguration::class)
class LedgerBalancesTest
    @Autowired
    constructor(
        private val ledger: LedgerService,
        private val jdbc: JdbcClient,
        private val tx: TransactionTemplate,
    ) {
        private val scope = Ids.newId().toString().takeLast(12)
        private val cash = AccountCode("asset:provider:$scope")
        private val held = AccountCode("liability:escrow:$scope:buyer")
        private val fees = AccountCode("revenue:fees:$scope")
        private var keys = 0

        private fun open() {
            ledger.openAccount(cash, AccountType.ASSET, BalanceStrategy.SNAPSHOT)
            ledger.openAccount(held, AccountType.LIABILITY, BalanceStrategy.RUNNING)
            ledger.openAccount(fees, AccountType.REVENUE, BalanceStrategy.SNAPSHOT)
        }

        private fun deposit(birr: String) =
            ledger.post(
                JournalRequest(
                    "$scope-${keys++}-${Ids.newId()}",
                    "DEPOSIT_VERIFIED",
                    listOf(Posting.debit(cash, Money.parse(birr)), Posting.credit(held, Money.parse(birr))),
                ),
            )

        private fun fullRecompute(code: AccountCode): Long =
            jdbc
                .sql(
                    """
                    SELECT coalesce(sum(CASE e.side WHEN 'DEBIT' THEN e.amount ELSE -e.amount END), 0)::bigint
                    FROM ledger_entries e JOIN ledger_accounts a ON a.id = e.account_id WHERE a.code = :code
                    """.trimIndent(),
                ).param("code", code.value)
                .query(Long::class.java)
                .single()

        private fun accountId(code: AccountCode): UUID = ledger.findAccount(code)!!.id

        private fun assertRejected(
            expected: String,
            block: () -> Unit,
        ) {
            val error = assertFails { tx.executeWithoutResult { block() } }
            assertContains(generateSequence(error) { it.cause }.mapNotNull { it.message }.joinToString(" | "), expected)
        }

        @Test
        fun `running balance is maintained by the database on every entry`() {
            open()
            deposit("100.00")
            deposit("23.45")
            assertEquals(Money.parse("123.45"), ledger.balance(held))
            assertEquals(-fullRecompute(held), ledger.balance(held).centimes, "liability is credit-normal")
            assertEquals(Money.parse("123.45"), ledger.balance(cash))
        }

        @Test
        fun `snapshot plus later entries equals a full recomputation`() {
            open()
            repeat(5) { deposit("10.00") }
            assertTrue(ledger.snapshotBalances() >= 1)
            repeat(3) { deposit("1.50") }
            assertEquals(Money.parse("54.50"), ledger.balance(cash))
            assertEquals(fullRecompute(cash), ledger.balance(cash).centimes)
            ledger.snapshotBalances()
            assertEquals(Money.parse("54.50"), ledger.balance(cash))
        }

        @Test
        fun `a running balance cannot end a transaction negative but may dip within it`() {
            open()
            deposit("10.00")
            val heldId = accountId(held)
            val cashId = accountId(cash)

            fun entry(
                txn: UUID,
                account: UUID,
                side: String,
                amount: Long,
            ) = jdbc
                .sql("INSERT INTO ledger_entries (id, transaction_id, account_id, side, amount) VALUES (:id, :t, :a, :s, :m)")
                .param("id", Ids.newId())
                .param("t", txn)
                .param("a", account)
                .param("s", side)
                .param("m", amount)
                .update()

            fun transaction(): UUID =
                Ids.newId().also {
                    jdbc
                        .sql("INSERT INTO ledger_transactions (id, idempotency_key, request_hash, kind) VALUES (:id, :k, :h, 'TEST')")
                        .param("id", it)
                        .param("k", "raw-$it")
                        .param("h", "0".repeat(64))
                        .update()
                }

            // Withdrawing more than is held fails at commit.
            assertRejected("negative balance") {
                val t = transaction()
                entry(t, heldId, "DEBIT", 1_001)
                entry(t, cashId, "CREDIT", 1_001)
            }
            // Going negative mid-transaction and back is fine: the check sees the final balance.
            tx.executeWithoutResult {
                val t = transaction()
                entry(t, heldId, "DEBIT", 1_500)
                entry(t, cashId, "CREDIT", 1_500)
                entry(t, cashId, "DEBIT", 600)
                entry(t, heldId, "CREDIT", 600)
            }
            assertEquals(Money.ofCentimes(100), ledger.balance(held))
        }

        @Test
        fun `running balances and snapshots cannot be written directly`() {
            open()
            deposit("5.00")
            ledger.snapshotBalances()
            val heldId = accountId(held)
            assertRejected("maintained by the ledger only") {
                jdbc.sql("UPDATE ledger_account_balances SET balance = 999999 WHERE account_id = :a").param("a", heldId).update()
            }
            assertRejected("maintained by the ledger only") {
                jdbc.sql("DELETE FROM ledger_account_balances WHERE account_id = :a").param("a", heldId).update()
            }
            assertRejected("maintained by the ledger only") {
                jdbc.sql("INSERT INTO ledger_account_balances (account_id, balance) VALUES (:a, 1)").param("a", accountId(fees)).update()
            }
            assertRejected("append-only") { jdbc.sql("TRUNCATE ledger_account_balances").update() }
            assertRejected("append-only") {
                jdbc
                    .sql(
                        "UPDATE ledger_balance_snapshots SET debit_minus_credit = 0 WHERE account_id = :a",
                    ).param("a", accountId(cash))
                    .update()
            }
            assertRejected("append-only") {
                jdbc.sql("DELETE FROM ledger_balance_snapshots WHERE account_id = :a").param("a", accountId(cash)).update()
            }
        }

        @Test
        fun `snapshots taken while postings run concurrently never lose or double-count an entry`() {
            open()
            val writers = 8
            val postsEach = 25
            val running = AtomicBoolean(true)
            val pool = Executors.newFixedThreadPool(writers + 1)
            try {
                val snapshotter =
                    pool.submit(
                        Callable {
                            var taken = 0
                            while (running.get()) {
                                taken += ledger.snapshotBalances()
                            }
                            taken
                        },
                    )
                pool.invokeAll(List(writers) { Callable { repeat(postsEach) { deposit("0.01") } } }).forEach { it.get() }
                running.set(false)
                assertTrue(snapshotter.get() > 0, "snapshots were taken during the run")
            } finally {
                pool.shutdownNow()
            }
            val expected = Money.ofCentimes((writers * postsEach).toLong())
            assertEquals(expected, ledger.balance(cash))
            assertEquals(expected, ledger.balance(held))
            assertEquals(fullRecompute(cash), ledger.balance(cash).centimes)
        }

        @Test
        fun `audit finds no account whose maintained balance differs from its entries`() {
            open()
            repeat(3) { deposit("2.00") }
            ledger.snapshotBalances()
            deposit("1.00")
            assertEquals(emptyList(), ledger.auditBalances())
        }
    }
