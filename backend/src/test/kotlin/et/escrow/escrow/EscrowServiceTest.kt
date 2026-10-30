package et.escrow.escrow

import et.escrow.TestcontainersConfiguration
import et.escrow.audit.AuditTrail
import et.escrow.ledger.AccountCode
import et.escrow.ledger.LedgerService
import et.escrow.shared.Ids
import et.escrow.shared.Money
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

@SpringBootTest(properties = ["audit.anchors.enabled=false", "ledger.snapshots.enabled=false"])
@Import(TestcontainersConfiguration::class)
class EscrowServiceTest
    @Autowired
    constructor(
        private val escrows: EscrowService,
        private val ledger: LedgerService,
        private val audit: AuditTrail,
        private val jdbc: JdbcClient,
        private val tx: TransactionTemplate,
    ) {
        private val tag = Ids.newId().toString().takeLast(12)
        private val buyer = "user:buyer-$tag"
        private val seller = "user:seller-$tag"
        private val provider = "test_$tag"

        private fun terms(
            amount: String = "5000.00",
            feePayer: FeePayer = FeePayer.SELLER,
        ) = NewAgreement(
            buyerId = buyer,
            sellerId = seller,
            amount = Money.parse(amount),
            feeBasisPoints = 100,
            feePayer = feePayer,
            description = "Used phone",
            deliveryDeadline = Instant.now().plus(3, ChronoUnit.DAYS),
            inspectionHours = 48,
            termsVersion = "2026-10-v1",
            payoutDestination = "telebirr:0911000000",
        )

        private fun funded(feePayer: FeePayer = FeePayer.SELLER): EscrowView {
            val escrow = escrows.create(terms(feePayer = feePayer), buyer)
            escrows.accept(escrow.id, Party.BUYER, buyer)
            escrows.accept(escrow.id, Party.SELLER, seller)
            return escrows.confirmDeposit(escrow.id, provider, "TB-$tag", escrow.settlement.deposit, "system:deposit-matcher")
        }

        private fun balance(code: AccountCode) = ledger.balance(code)

        private fun count(
            sql: String,
            id: UUID,
        ) = jdbc
            .sql(sql)
            .param("id", id.toString())
            .query(Long::class.java)
            .single()

        private fun assertRejected(
            expected: String,
            block: () -> Unit,
        ) {
            val error = assertFails { tx.executeWithoutResult { block() } }
            assertContains(generateSequence(error) { it.cause }.mapNotNull { it.message }.joinToString(" | "), expected)
        }

        @Test
        fun `application and database transition tables are identical`() {
            val db =
                jdbc
                    .sql("SELECT event, from_state, to_state FROM escrow_transitions")
                    .query { rs, _ ->
                        Triple(
                            EscrowEvent.valueOf(rs.getString(1)),
                            EscrowState.valueOf(rs.getString(2)),
                            EscrowState.valueOf(rs.getString(3)),
                        )
                    }.list()
                    .toSet()
            assertEquals(EscrowTransitions.all(), db)
        }

        @Test
        fun `terminal states have no outgoing transitions`() {
            val terminal = EscrowState.entries.filter { it.terminal }
            assertTrue(EscrowTransitions.all().none { it.second in terminal })
        }

        @Test
        fun `happy path from agreement to release keeps ledger, audit and outbox in step`() {
            val created = escrows.create(terms(), buyer)
            assertEquals(EscrowState.DRAFT, created.state)
            assertEquals(EscrowState.DRAFT, escrows.accept(created.id, Party.BUYER, buyer).state)
            assertEquals(EscrowState.AWAITING_DEPOSIT, escrows.accept(created.id, Party.SELLER, seller).state)

            val funded = escrows.confirmDeposit(created.id, provider, "TB-1", Money.parse("5000.00"), "system")
            assertEquals(EscrowState.FUNDED, funded.state)
            assertEquals(Money.parse("5000.00"), balance(EscrowService.buyerHeld(created.id)))
            assertEquals(Money.parse("5000.00"), balance(AccountCode("asset:provider:$provider")))

            assertEquals(EscrowState.DELIVERED, escrows.markDelivered(created.id, seller).state)
            val released = escrows.confirmReceipt(created.id, buyer)
            assertEquals(EscrowState.RELEASE_PENDING, released.state)

            assertEquals(Money.ZERO, balance(EscrowService.buyerHeld(created.id)))
            assertEquals(Money.parse("4950.00"), balance(EscrowService.sellerOwed(created.id)))

            val history = audit.history(EscrowService.ENTITY, created.id.toString()).map { it.action }
            assertEquals(
                listOf(
                    "CREATED",
                    "BUYER_ACCEPTED",
                    "SELLER_ACCEPTED",
                    "BOTH_ACCEPTED",
                    "DEPOSIT_CONFIRMED",
                    "DELIVERED",
                    "RECEIPT_CONFIRMED",
                ),
                history,
            )
            assertTrue(audit.verifyChain(EscrowService.ENTITY, created.id.toString()).intact)
            assertEquals(5, count("SELECT count(*) FROM outbox_events WHERE aggregate_id = :id", created.id))
            assertEquals(4, released.version, "four transitions; creation is version 0")
        }

        @Test
        fun `buyer-paid fee is added to the deposit and the seller receives the full amount`() {
            val escrow = funded(FeePayer.BUYER)
            assertEquals(Money.parse("5050.00"), escrow.settlement.deposit)
            escrows.confirmReceipt(escrow.id, buyer)
            assertEquals(Money.parse("5000.00"), balance(EscrowService.sellerOwed(escrow.id)))
        }

        @Test
        fun `a deposit of the wrong amount changes nothing`() {
            val escrow = escrows.create(terms(), buyer)
            escrows.accept(escrow.id, Party.BUYER, buyer)
            escrows.accept(escrow.id, Party.SELLER, seller)
            assertFailsWith<DepositAmountMismatchException> {
                escrows.confirmDeposit(escrow.id, provider, "TB-x", Money.parse("4999.99"), "system")
            }
            assertEquals(EscrowState.AWAITING_DEPOSIT, escrows.find(escrow.id).state)
            assertEquals(Money.ZERO, balance(EscrowService.buyerHeld(escrow.id)))
            assertEquals(EscrowState.DEPOSIT_REVIEW, escrows.flagDepositMismatch(escrow.id, "system", "short by 0.01").state)
        }

        @Test
        fun `illegal transitions and wrong actors are rejected without side effects`() {
            val escrow = escrows.create(terms(), buyer)
            assertFailsWith<IllegalTransitionException> { escrows.markDelivered(escrow.id, seller) }
            assertFailsWith<IllegalTransitionException> { escrows.confirmReceipt(escrow.id, buyer) }
            assertFailsWith<NotAPartyException> { escrows.accept(escrow.id, Party.SELLER, buyer) }
            val funded = funded()
            assertFailsWith<NotAPartyException> { escrows.markDelivered(funded.id, buyer) }
            assertFailsWith<NotAPartyException> { escrows.confirmReceipt(funded.id, seller) }
            assertFailsWith<NotAPartyException> { escrows.openDispute(funded.id, "user:stranger", "x") }
            assertEquals(EscrowState.DRAFT, escrows.find(escrow.id).state)
            assertEquals(0, escrows.find(escrow.id).version)
        }

        @Test
        fun `a dispute resolved as a refund returns the full deposit and charges no fee`() {
            val escrow = funded()
            escrows.markDelivered(escrow.id, seller)
            assertEquals(EscrowState.DISPUTED, escrows.openDispute(escrow.id, buyer, "item not as described").state)
            val resolved = escrows.resolveDispute(escrow.id, "operator:alice", releaseToSeller = false, note = "photos confirm damage")
            assertEquals(EscrowState.REFUND_PENDING, resolved.state)
            assertEquals(Money.parse("5000.00"), balance(EscrowService.refundOwed(escrow.id)))
            assertEquals(Money.ZERO, balance(EscrowService.buyerHeld(escrow.id)))
            assertEquals(Money.ZERO, balance(EscrowService.sellerOwed(escrow.id)))
        }

        @Test
        fun `fifty concurrent release requests produce exactly one release`() {
            val escrow = funded()
            escrows.markDelivered(escrow.id, seller)
            val results = race(50) { escrows.confirmReceipt(escrow.id, buyer) }
            assertEquals(1, results.count { it.isSuccess })
            assertTrue(results.filter { it.isFailure }.all { it.exceptionOrNull() is IllegalTransitionException })
            assertEquals(Money.parse("4950.00"), balance(EscrowService.sellerOwed(escrow.id)))
            assertEquals(
                1,
                count(
                    "SELECT count(*) FROM ledger_transactions WHERE escrow_id = CAST(:id AS uuid) AND kind = 'RECEIPT_CONFIRMED'",
                    escrow.id,
                ),
            )
        }

        @Test
        fun `a release racing a dispute has exactly one winner and the books match it`() {
            repeat(5) {
                val escrow = funded()
                escrows.markDelivered(escrow.id, seller)
                val start = CountDownLatch(1)
                val pool = Executors.newFixedThreadPool(2)
                try {
                    val release = pool.submit(Callable { start.await().let { runCatching { escrows.confirmReceipt(escrow.id, buyer) } } })
                    val dispute =
                        pool.submit(
                            Callable { start.await().let { runCatching { escrows.openDispute(escrow.id, buyer, "late") } } },
                        )
                    start.countDown()
                    assertEquals(1, listOf(release.get(), dispute.get()).count { it.isSuccess })
                } finally {
                    pool.shutdownNow()
                }
                when (escrows.find(escrow.id).state) {
                    EscrowState.RELEASE_PENDING -> assertEquals(Money.parse("4950.00"), balance(EscrowService.sellerOwed(escrow.id)))
                    EscrowState.DISPUTED -> assertEquals(Money.parse("5000.00"), balance(EscrowService.buyerHeld(escrow.id)))
                    else -> error("unexpected state")
                }
            }
        }

        @Test
        fun `every escrow gets its own short reference`() {
            val references = List(20) { escrows.create(terms(), buyer).reference }
            assertTrue(references.all { Regex("^ESC-[0-9A-HJKMNP-TV-Z]{4}-[0-9A-HJKMNP-TV-Z]{4}$").matches(it) }, references.toString())
            assertEquals(references.size, references.toSet().size)
            val escrow = escrows.find(escrows.create(terms(), buyer).id)
            assertEquals(escrow.reference, escrows.forParty(buyer).first { it.id == escrow.id }.reference)
        }

        @Test
        fun `the database rejects state changes outside the state machine`() {
            val escrow = escrows.create(terms(), buyer)
            assertRejected("cannot move from DRAFT to RELEASED") {
                jdbc.sql("UPDATE escrows SET state = 'RELEASED', version = version + 1 WHERE id = :id").param("id", escrow.id).update()
            }
            assertRejected("version must advance by exactly one") {
                jdbc.sql("UPDATE escrows SET state = 'CANCELLED', version = version + 5 WHERE id = :id").param("id", escrow.id).update()
            }
            assertRejected("never deleted") { jdbc.sql("DELETE FROM escrows WHERE id = :id").param("id", escrow.id).update() }
            assertRejected("identity is immutable") {
                jdbc
                    .sql("UPDATE escrows SET reference = 'ESC-0000-0000', state = 'CANCELLED', version = version + 1 WHERE id = :id")
                    .param("id", escrow.id)
                    .update()
            }
            assertRejected("must start in DRAFT") {
                jdbc
                    .sql("INSERT INTO escrows (id, agreement_id, state) VALUES (:id, :a, 'FUNDED')")
                    .param("id", Ids.newId())
                    .param("a", escrow.agreementId)
                    .update()
            }
        }

        @Test
        fun `agreement terms and acceptances cannot be changed`() {
            val escrow = escrows.create(terms(), buyer)
            escrows.accept(escrow.id, Party.BUYER, buyer)
            assertRejected("terms are immutable") {
                jdbc.sql("UPDATE agreements SET amount = 1 WHERE id = :id").param("id", escrow.agreementId).update()
            }
            assertRejected("terms are immutable") {
                jdbc
                    .sql(
                        "UPDATE agreements SET payout_destination = 'telebirr:0999' WHERE id = :id",
                    ).param("id", escrow.agreementId)
                    .update()
            }
            assertRejected("cannot be changed or withdrawn") {
                jdbc.sql("UPDATE agreements SET buyer_accepted_at = NULL WHERE id = :id").param("id", escrow.agreementId).update()
            }
            assertRejected("never deleted") { jdbc.sql("DELETE FROM agreements WHERE id = :id").param("id", escrow.agreementId).update() }
            assertNull(escrows.find(escrow.id).sellerAcceptedAt)
        }

        private fun <T> race(
            threads: Int,
            action: () -> T,
        ): List<Result<T>> {
            val start = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(threads)
            try {
                val futures = List(threads) { pool.submit(Callable { start.await().let { runCatching(action) } }) }
                start.countDown()
                return futures.map { it.get() }
            } finally {
                pool.shutdownNow()
            }
        }
    }
