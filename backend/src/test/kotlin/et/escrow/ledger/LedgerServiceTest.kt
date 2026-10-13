package et.escrow.ledger

import et.escrow.TestcontainersConfiguration
import et.escrow.shared.Ids
import et.escrow.shared.Money
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import java.sql.Timestamp
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@SpringBootTest
@Import(TestcontainersConfiguration::class)
class LedgerServiceTest
    @Autowired
    constructor(
        private val ledger: LedgerService,
        private val jdbc: JdbcClient,
    ) {
        /** Fresh account codes per test: the ledger is append-only, so tests never clean up. */
        private val scope = Ids.newId().toString().takeLast(12)
        private val cash = AccountCode("asset:provider:$scope")
        private val buyerHeld = AccountCode("liability:escrow:$scope:buyer")
        private val sellerOwed = AccountCode("liability:escrow:$scope:seller")
        private val fees = AccountCode("revenue:fees:$scope")
        private val inFlight = AccountCode("clearing:payouts_in_flight:$scope")

        private fun openAll() {
            ledger.openAccount(cash, AccountType.ASSET, BalanceStrategy.SNAPSHOT)
            ledger.openAccount(buyerHeld, AccountType.LIABILITY, BalanceStrategy.RUNNING)
            ledger.openAccount(sellerOwed, AccountType.LIABILITY, BalanceStrategy.RUNNING)
            ledger.openAccount(fees, AccountType.REVENUE, BalanceStrategy.SNAPSHOT)
            ledger.openAccount(inFlight, AccountType.CLEARING, BalanceStrategy.SNAPSHOT)
        }

        private fun key(name: String) = "$scope-$name"

        private fun entryCount(txn: java.util.UUID) =
            jdbc
                .sql("SELECT count(*) FROM ledger_entries WHERE transaction_id = :t")
                .param("t", txn)
                .query(Long::class.java)
                .single()

        @Test
        fun `full escrow lifecycle keeps every account correct`() {
            openAll()
            val gross = Money.parse("5000.00")
            val fee = gross.basisPoints(100)
            val net = gross - fee

            ledger.post(
                JournalRequest(key("deposit"), "DEPOSIT_VERIFIED", listOf(Posting.debit(cash, gross), Posting.credit(buyerHeld, gross))),
            )
            assertEquals(gross, ledger.balance(cash))
            assertEquals(gross, ledger.balance(buyerHeld))

            ledger.post(
                JournalRequest(
                    key("release"),
                    "RELEASE_AUTHORISED",
                    listOf(Posting.debit(buyerHeld, gross), Posting.credit(sellerOwed, net), Posting.credit(fees, fee)),
                ),
            )
            ledger.post(
                JournalRequest(key("submit"), "PAYOUT_SUBMITTED", listOf(Posting.debit(sellerOwed, net), Posting.credit(inFlight, net))),
            )
            assertEquals(net, ledger.balance(inFlight), "money submitted but unconfirmed is visible")

            ledger.post(
                JournalRequest(key("confirm"), "PAYOUT_CONFIRMED", listOf(Posting.debit(inFlight, net), Posting.credit(cash, net))),
            )

            assertEquals(fee, ledger.balance(cash), "only the platform fee remains in the provider account")
            assertEquals(Money.ZERO, ledger.balance(buyerHeld))
            assertEquals(Money.ZERO, ledger.balance(sellerOwed))
            assertEquals(Money.ZERO, ledger.balance(inFlight))
            assertEquals(fee, ledger.balance(fees))
        }

        @Test
        fun `rejects unbalanced, single-sided and non-positive requests before touching the database`() {
            assertFailsWith<UnbalancedTransactionException> {
                JournalRequest(
                    key("x"),
                    "TEST",
                    listOf(Posting.debit(cash, Money.ofCentimes(100)), Posting.credit(buyerHeld, Money.ofCentimes(99))),
                )
            }
            assertFailsWith<IllegalArgumentException> {
                JournalRequest(key("x"), "TEST", listOf(Posting.debit(cash, Money.ofCentimes(100))))
            }
            assertFailsWith<IllegalArgumentException> { Posting.debit(cash, Money.ZERO) }
            assertFailsWith<IllegalArgumentException> { Posting.debit(cash, Money.ofCentimes(-1)) }
            assertFailsWith<IllegalArgumentException> { JournalRequest("", "TEST", emptyList()) }
            assertFailsWith<IllegalArgumentException> { AccountCode("Asset:Provider") }
        }

        @Test
        fun `rejects postings to unknown accounts and records nothing`() {
            ledger.openAccount(cash, AccountType.ASSET, BalanceStrategy.SNAPSHOT)
            val request =
                JournalRequest(
                    key("unknown"),
                    "TEST",
                    listOf(Posting.debit(cash, Money.ofCentimes(100)), Posting.credit(buyerHeld, Money.ofCentimes(100))),
                )
            assertFailsWith<UnknownAccountException> { ledger.post(request) }
            val recorded =
                jdbc
                    .sql("SELECT count(*) FROM ledger_transactions WHERE idempotency_key = :k")
                    .param("k", request.idempotencyKey)
                    .query(Long::class.java)
                    .single()
            assertEquals(0, recorded)
        }

        @Test
        fun `replaying the same request records it once`() {
            openAll()
            val request =
                JournalRequest(
                    key("replay"),
                    "DEPOSIT_VERIFIED",
                    listOf(Posting.debit(cash, Money.parse("10")), Posting.credit(buyerHeld, Money.parse("10"))),
                )
            val first = ledger.post(request)
            val reordered = request.copy(postings = request.postings.reversed())
            val second = ledger.post(reordered)

            assertFalse(first.replayed)
            assertTrue(second.replayed)
            assertEquals(first.id, second.id)
            assertEquals(2, entryCount(first.id))
            assertEquals(Money.parse("10"), ledger.balance(cash))
        }

        @Test
        fun `reusing a key for different contents is rejected`() {
            openAll()
            ledger.post(
                JournalRequest(
                    key("conflict"),
                    "TEST",
                    listOf(Posting.debit(cash, Money.parse("10")), Posting.credit(buyerHeld, Money.parse("10"))),
                ),
            )
            assertFailsWith<IdempotencyConflictException> {
                ledger.post(
                    JournalRequest(
                        key("conflict"),
                        "TEST",
                        listOf(Posting.debit(cash, Money.parse("11")), Posting.credit(buyerHeld, Money.parse("11"))),
                    ),
                )
            }
            assertEquals(Money.parse("10"), ledger.balance(cash))
        }

        @Test
        fun `concurrent posts with one key produce exactly one transaction`() {
            openAll()
            val request =
                JournalRequest(
                    key("race"),
                    "DEPOSIT_VERIFIED",
                    listOf(Posting.debit(cash, Money.parse("7")), Posting.credit(buyerHeld, Money.parse("7"))),
                )
            val threads = 20
            val start = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(threads)
            try {
                val results =
                    pool
                        .invokeAll(List(threads) { Callable { start.await().let { ledger.post(request) } } }.also { start.countDown() })
                        .map { it.get() }
                assertEquals(1, results.map { it.id }.toSet().size)
                assertEquals(1, results.count { !it.replayed })
            } finally {
                pool.shutdownNow()
            }
            assertEquals(Money.parse("7"), ledger.balance(cash))
        }

        @Test
        fun `opening an account is idempotent but its type and balance strategy cannot change`() {
            val first = ledger.openAccount(cash, AccountType.ASSET, BalanceStrategy.SNAPSHOT)
            assertEquals(first, ledger.openAccount(cash, AccountType.ASSET, BalanceStrategy.SNAPSHOT))
            assertFailsWith<AccountConflictException> { ledger.openAccount(cash, AccountType.LIABILITY, BalanceStrategy.SNAPSHOT) }
            assertFailsWith<AccountConflictException> { ledger.openAccount(cash, AccountType.ASSET, BalanceStrategy.RUNNING) }
        }

        @Test
        fun `a balance as it stood at a moment counts exactly the entries dated by then, whichever snapshot it starts from`() {
            openAll()

            fun deposit(
                name: String,
                amount: String,
            ) = ledger.post(
                JournalRequest(
                    key(name),
                    "DEPOSIT_VERIFIED",
                    listOf(Posting.debit(cash, Money.parse(amount)), Posting.credit(buyerHeld, Money.parse(amount))),
                ),
            )
            val first = deposit("as-of-1", "100.00")
            val second = deposit("as-of-2", "50.00")
            assertEquals(Money.ZERO, ledger.balanceAsOf(cash, first.createdAt.minusMillis(1)))
            assertEquals(Money.parse("100.00"), ledger.balanceAsOf(cash, first.createdAt))
            assertEquals(Money.parse("150.00"), ledger.balanceAsOf(cash, second.createdAt))

            ledger.snapshotBalances()
            val third = deposit("as-of-3", "25.00")
            assertEquals(Money.parse("175.00"), ledger.balanceAsOf(cash, third.createdAt), "snapshot plus the entries after it")
            assertEquals(Money.parse("150.00"), ledger.balanceAsOf(cash, second.createdAt))
            assertEquals(ledger.balance(cash), ledger.balanceAsOf(cash, third.createdAt.plusSeconds(3600)))

            // A snapshot whose time is earlier than entries it covers (a posting that began just before the snapshot
            // and committed while it waited for its lock): the entries dated after the moment are taken back out.
            val account = ledger.findAccount(cash)!!.id
            jdbc
                .sql(
                    """
                    INSERT INTO ledger_balance_snapshots (account_id, through_seq, debit_minus_credit, created_at)
                    SELECT :account, max(seq), 17500, :at FROM ledger_entries WHERE account_id = :account
                    """.trimIndent(),
                ).param("account", account)
                .param("at", Timestamp.from(first.createdAt))
                .update()
            assertEquals(Money.parse("100.00"), ledger.balanceAsOf(cash, first.createdAt))
            assertEquals(Money.parse("175.00"), ledger.balanceAsOf(cash, third.createdAt))
            assertTrue(ledger.auditBalances().none { it.code == cash })
        }
    }
