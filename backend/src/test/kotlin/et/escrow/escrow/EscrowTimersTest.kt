package et.escrow.escrow

import et.escrow.TestcontainersConfiguration
import et.escrow.audit.AuditTrail
import et.escrow.ledger.LedgerService
import et.escrow.shared.Ids
import et.escrow.shared.Money
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@SpringBootTest(
    properties = [
        "audit.anchors.enabled=false",
        "ledger.snapshots.enabled=false",
        "escrow.timers.enabled=false",
        "escrow.deposit-window=PT2H",
    ],
)
@Import(TestcontainersConfiguration::class)
class EscrowTimersTest
    @Autowired
    constructor(
        private val escrows: EscrowService,
        private val timers: EscrowTimers,
        private val ledger: LedgerService,
        private val audit: AuditTrail,
        private val jdbc: JdbcClient,
        private val tx: TransactionTemplate,
    ) {
        private val tag = Ids.newId().toString().takeLast(12)
        private val buyer = "user:buyer-$tag"
        private val seller = "user:seller-$tag"

        private fun accepted(): EscrowView {
            val escrow =
                escrows.create(
                    NewAgreement(
                        buyerId = buyer,
                        sellerId = seller,
                        amount = Money.parse("1000.00"),
                        feeBasisPoints = 200,
                        feePayer = FeePayer.SELLER,
                        description = "Laptop",
                        deliveryDeadline = Instant.now().plus(3, ChronoUnit.DAYS),
                        inspectionHours = 48,
                        termsVersion = "2026-10-v1",
                        payoutDestination = "telebirr:0911000001",
                    ),
                    buyer,
                )
            escrows.accept(escrow.id, Party.BUYER, buyer)
            return escrows.accept(escrow.id, Party.SELLER, seller)
        }

        private fun delivered(): EscrowView {
            val escrow = accepted()
            escrows.confirmDeposit(escrow.id, "timers_$tag", "TB-$tag", escrow.settlement.deposit, "system")
            return escrows.markDelivered(escrow.id, seller)
        }

        private data class TimerRow(
            val fireAt: Instant,
            val firedAt: Instant?,
            val outcome: String?,
        )

        private fun timer(
            escrowId: UUID,
            kind: TimerKind,
        ): TimerRow? =
            jdbc
                .sql("SELECT fire_at, fired_at, outcome FROM escrow_timers WHERE escrow_id = :id AND kind = :kind")
                .param("id", escrowId)
                .param("kind", kind.name)
                .query { rs, _ -> TimerRow(rs.getTimestamp(1).toInstant(), rs.getTimestamp(2)?.toInstant(), rs.getString(3)) }
                .optional()
                .orElse(null)

        private val later = Instant.now().plus(3, ChronoUnit.DAYS)

        @Test
        fun `accepting schedules the deposit deadline and firing it expires an unfunded escrow`() {
            val escrow = accepted()
            val deadline = assertNotNull(timer(escrow.id, TimerKind.DEPOSIT_DEADLINE))
            assertTrue(Duration.between(Instant.now(), deadline.fireAt) in Duration.ofMinutes(110)..Duration.ofMinutes(121))

            timers.fireDue(asOf = Instant.now())
            assertEquals(EscrowState.AWAITING_DEPOSIT, escrows.find(escrow.id).state, "not due yet")

            timers.fireDue(asOf = later)
            assertEquals(EscrowState.EXPIRED, escrows.find(escrow.id).state)
            assertEquals("APPLIED", timer(escrow.id, TimerKind.DEPOSIT_DEADLINE)?.outcome)
            assertEquals(EscrowTimers.ACTOR, audit.history(EscrowService.ENTITY, escrow.id.toString()).last().actor)
        }

        @Test
        fun `a deposit that arrives first supersedes the deadline`() {
            val escrow = accepted()
            escrows.confirmDeposit(escrow.id, "timers_$tag", "TB-1", escrow.settlement.deposit, "system")
            timers.fireDue(asOf = later)
            assertEquals(EscrowState.FUNDED, escrows.find(escrow.id).state)
            assertEquals("SUPERSEDED", timer(escrow.id, TimerKind.DEPOSIT_DEADLINE)?.outcome)
        }

        @Test
        fun `the inspection deadline releases a delivered escrow with the release posting`() {
            val escrow = delivered()
            val inspection = assertNotNull(timer(escrow.id, TimerKind.INSPECTION_DEADLINE))
            assertTrue(Duration.between(Instant.now(), inspection.fireAt) in Duration.ofHours(47)..Duration.ofHours(48))
            assertNull(inspection.firedAt)

            timers.fireDue(asOf = later)
            assertEquals(EscrowState.RELEASE_PENDING, escrows.find(escrow.id).state)
            assertEquals(Money.parse("980.00"), ledger.balance(EscrowService.sellerOwed(escrow.id)))
            assertEquals("APPLIED", timer(escrow.id, TimerKind.INSPECTION_DEADLINE)?.outcome)
        }

        @Test
        fun `the inspection deadline racing a dispute has exactly one outcome`() {
            repeat(5) {
                val escrow = delivered()
                val start = CountDownLatch(1)
                val pool = Executors.newFixedThreadPool(2)
                try {
                    val fire = pool.submit(Callable { start.await().let { timers.fireDue(asOf = later) } })
                    val dispute =
                        pool.submit(
                            Callable { start.await().let { runCatching { escrows.openDispute(escrow.id, buyer, "broken") } } },
                        )
                    start.countDown()
                    fire.get()
                    dispute.get()
                } finally {
                    pool.shutdownNow()
                }
                val state = escrows.find(escrow.id).state
                val outcome = timer(escrow.id, TimerKind.INSPECTION_DEADLINE)?.outcome
                when (state) {
                    EscrowState.RELEASE_PENDING -> assertEquals("APPLIED", outcome)
                    EscrowState.DISPUTED -> {
                        assertEquals("SUPERSEDED", outcome)
                        assertEquals(Money.parse("1000.00"), ledger.balance(EscrowService.buyerHeld(escrow.id)))
                    }
                    else -> error("unexpected state $state")
                }
            }
        }

        @Test
        fun `parallel workers fire each due timer exactly once`() {
            val due = List(10) { delivered() }
            val pool = Executors.newFixedThreadPool(4)
            try {
                pool.invokeAll(List(4) { Callable { timers.fireDue(asOf = later) } }).forEach { it.get() }
            } finally {
                pool.shutdownNow()
            }
            for (escrow in due) {
                assertEquals(EscrowState.RELEASE_PENDING, escrows.find(escrow.id).state)
                val elapsed = audit.history(EscrowService.ENTITY, escrow.id.toString()).count { it.action == "INSPECTION_ELAPSED" }
                assertEquals(1, elapsed)
            }
        }

        @Test
        fun `a timer's schedule cannot be changed and it fires only once`() {
            val escrow = accepted()
            val error =
                assertFails {
                    tx.executeWithoutResult {
                        jdbc.sql("UPDATE escrow_timers SET fire_at = now() WHERE escrow_id = :id").param("id", escrow.id).update()
                    }
                }
            assertContains(generateSequence(error) { it.cause }.mapNotNull { it.message }.joinToString(), "can only be fired, once")
            timers.fireDue(asOf = later)
            val refire =
                assertFails {
                    tx.executeWithoutResult {
                        jdbc
                            .sql("UPDATE escrow_timers SET fired_at = now(), outcome = 'SUPERSEDED' WHERE escrow_id = :id")
                            .param("id", escrow.id)
                            .update()
                    }
                }
            assertContains(generateSequence(refire) { it.cause }.mapNotNull { it.message }.joinToString(), "can only be fired, once")
        }
    }
