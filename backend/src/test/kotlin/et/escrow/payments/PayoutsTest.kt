package et.escrow.payments

import et.escrow.TestcontainersConfiguration
import et.escrow.audit.AuditTrail
import et.escrow.escrow.EscrowService
import et.escrow.escrow.EscrowState
import et.escrow.escrow.EscrowView
import et.escrow.escrow.FeePayer
import et.escrow.escrow.NewAgreement
import et.escrow.escrow.Party
import et.escrow.ledger.LedgerService
import et.escrow.ops.Limits
import et.escrow.ops.SystemFlags
import et.escrow.shared.Ids
import et.escrow.shared.Money
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.random.Random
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
        "payments.simulated.enabled=true",
        "payments.payouts.enabled=false",
        "payments.resolver.enabled=false",
        "payments.payouts.max-attempts=3",
        "payments.payouts.retry-delay=PT1M",
        "payments.resolver.stale-after=PT5M",
    ],
)
@Import(TestcontainersConfiguration::class)
class PayoutsTest
    @Autowired
    constructor(
        private val worker: PayoutWorker,
        private val resolver: PayoutResolver,
        private val intents: PaymentIntents,
        private val providers: PaymentProviders,
        private val escrows: EscrowService,
        private val ledger: LedgerService,
        private val audit: AuditTrail,
        private val jdbc: JdbcClient,
        private val tx: TransactionTemplate,
        private val flags: SystemFlags,
        private val limits: Limits,
        private val settlement: PayoutSettlement,
        private val returns: ReceiptReturns,
    ) {
        private val tag = Ids.newId().toString().takeLast(12)
        private val buyer = "user:buyer-$tag"
        private val seller = "user:seller-$tag"
        private val simulator = providers.get(SimulatedProvider.NAME) as SimulatedProvider
        private val net = Money.parse("4950.00")
        private val deposit = Money.parse("5000.00")

        /** Fake but well-formed numbers, unique per escrow so each test can script its own payouts. */
        private fun wallet() = PayoutDestination("telebirr:09${Random.nextInt(10_000_000, 99_999_999)}")

        private fun funded(
            payTo: PayoutDestination = wallet(),
            refundTo: PayoutDestination? = wallet(),
        ): EscrowView {
            val escrow =
                escrows.create(
                    NewAgreement(
                        buyerId = buyer,
                        sellerId = seller,
                        amount = deposit,
                        feeBasisPoints = 100,
                        feePayer = FeePayer.SELLER,
                        description = "Used phone",
                        deliveryDeadline = Instant.now().plus(3, ChronoUnit.DAYS),
                        inspectionHours = 48,
                        termsVersion = "2026-10-v1",
                        payoutDestination = payTo.value,
                        refundDestination = refundTo?.value,
                    ),
                    buyer,
                )
            escrows.accept(escrow.id, Party.BUYER, buyer)
            escrows.accept(escrow.id, Party.SELLER, seller)
            return escrows.confirmDeposit(escrow.id, SimulatedProvider.NAME, "SIM-IN-${escrow.id}", deposit, "system:deposits")
        }

        private fun releasePending(payTo: PayoutDestination = wallet()): EscrowView = escrows.confirmReceipt(funded(payTo).id, buyer)

        private fun state(id: UUID) = escrows.find(id).state

        private fun intentFor(id: UUID) = intents.forEscrow(id).single()

        private fun reference(intent: PaymentIntent) = intent.toRequest().reference

        private val later get() = Instant.now().plus(10, ChronoUnit.MINUTES)

        /** What this escrow's postings left in an account: debits minus credits, so the money it holds there. */
        private fun net(
            escrowId: UUID,
            code: String,
        ): Long =
            jdbc
                .sql(
                    """
                    SELECT coalesce(sum(CASE e.side WHEN 'DEBIT' THEN e.amount ELSE -e.amount END), 0)
                    FROM ledger_entries e
                    JOIN ledger_transactions t ON t.id = e.transaction_id
                    JOIN ledger_accounts a ON a.id = e.account_id
                    WHERE t.escrow_id = :escrow AND a.code = :code
                    """.trimIndent(),
                ).param("escrow", escrowId)
                .param("code", code)
                .query(BigDecimal::class.java)
                .single()
                .longValueExact()

        private fun inFlight(escrowId: UUID) = -net(escrowId, "clearing:payouts_in_flight:simulated")

        private fun providerCash(escrowId: UUID) = net(escrowId, "asset:provider:simulated")

        private fun ledgerKinds(escrowId: UUID) =
            jdbc
                .sql("SELECT kind FROM ledger_transactions WHERE escrow_id = :escrow ORDER BY created_at")
                .param("escrow", escrowId)
                .query(String::class.java)
                .list()

        private fun assertBooksBalanced() {
            assertEquals(emptyList(), ledger.auditBalances(), "maintained balances equal full recomputation")
        }

        @Test
        fun `a release is submitted, paid once and confirmed, with the ledger and audit in step`() {
            val escrow = releasePending()
            val run = worker.run()
            assertTrue(run.succeeded >= 1)

            assertEquals(EscrowState.RELEASED, state(escrow.id))
            val intent = intentFor(escrow.id)
            assertEquals(IntentStatus.SUCCEEDED, intent.status)
            assertEquals(PayoutKind.RELEASE, intent.kind)
            assertEquals(net, intent.amount)
            assertEquals(1, simulator.submissions(reference(intent)))
            assertEquals(net, simulator.paid().single { it.reference == reference(intent) }.amount)

            assertEquals(Money.ZERO, ledger.balance(EscrowService.sellerOwed(escrow.id)))
            assertEquals(0, inFlight(escrow.id), "nothing left in flight")
            assertEquals(Money.parse("50.00").centimes, providerCash(escrow.id), "the provider account keeps only the fee")
            assertEquals(
                listOf("DEPOSIT_CONFIRMED", "RECEIPT_CONFIRMED", "PAYOUT_SUBMITTED", "PAYOUT_CONFIRMED"),
                ledgerKinds(escrow.id),
            )
            val history = audit.history(EscrowService.ENTITY, escrow.id.toString())
            assertEquals(listOf("PAYOUT_SUBMITTED", "PAYOUT_CONFIRMED"), history.takeLast(2).map { it.action })
            assertTrue(history.takeLast(2).all { it.actor == PayoutWorker.ACTOR })
            assertBooksBalanced()
        }

        @Test
        fun `a refund is paid to the refund destination`() {
            val refundTo = wallet()
            val escrow = funded(refundTo = refundTo)
            escrows.agreeRefund(escrow.id, buyer, "seller cannot deliver")
            worker.run()

            assertEquals(EscrowState.REFUNDED, state(escrow.id))
            val intent = intentFor(escrow.id)
            assertEquals(PayoutKind.REFUND, intent.kind)
            assertEquals(deposit, intent.amount)
            assertEquals(refundTo, intent.destination)
            assertEquals(Money.ZERO, ledger.balance(EscrowService.refundOwed(escrow.id)))
            assertEquals(0, providerCash(escrow.id), "a refund returns the whole deposit")
            assertBooksBalanced()
        }

        @Test
        fun `a refund without a refund destination waits for an operator`() {
            val escrow = funded(refundTo = null)
            escrows.agreeRefund(escrow.id, buyer, "seller cannot deliver")
            worker.run()
            assertEquals(EscrowState.REFUND_PENDING, state(escrow.id))
            assertTrue(intents.forEscrow(escrow.id).isEmpty())
        }

        @Test
        fun `a destination no provider can pay is left pending without an intent`() {
            val escrow = releasePending(PayoutDestination("card:test-$tag"))
            worker.run()
            assertEquals(EscrowState.RELEASE_PENDING, state(escrow.id))
            assertTrue(intents.forEscrow(escrow.id).isEmpty())
        }

        @Test
        fun `SUBMITTED is committed before the provider is called`() {
            val escrow = releasePending()
            val intent = assertNotNull(worker.prepareNext(skipped = everyOtherPendingEscrow(escrow.id)))
            assertEquals(escrow.id, intent.escrowId)
            assertEquals(0, simulator.submissions(reference(intent)), "not called yet")

            // Committed: a separate transaction sees it, and the money is already in flight.
            val seen = tx.execute { intents.find(intent.id) }
            assertEquals(IntentStatus.SUBMITTED, seen.status)
            assertNotNull(seen.submittedAt)
            assertEquals(EscrowState.PAYOUT_IN_FLIGHT, state(escrow.id))
            assertEquals(net.centimes, inFlight(escrow.id))
            assertEquals(Money.ZERO, ledger.balance(EscrowService.sellerOwed(escrow.id)))

            assertEquals(IntentStatus.SUCCEEDED, worker.execute(intent))
            assertEquals(EscrowState.RELEASED, state(escrow.id))
        }

        @Test
        fun `a timeout leaves the payout UNKNOWN and it is never submitted again`() {
            val payTo = wallet()
            simulator.script(payTo, SimulatedMode.TIMEOUT)
            val escrow = releasePending(payTo)
            worker.run()

            assertEquals(EscrowState.PAYOUT_UNKNOWN, state(escrow.id))
            val intent = intentFor(escrow.id)
            assertEquals(IntentStatus.UNKNOWN, intent.status)
            assertEquals(net.centimes, inFlight(escrow.id), "the money stays in flight")
            assertEquals(Money.ZERO, ledger.balance(EscrowService.sellerOwed(escrow.id)))

            repeat(3) {
                worker.run(asOf = later)
                resolver.resolve(asOf = later)
            }
            assertEquals(1, simulator.submissions(reference(intent)), "never resubmitted")
            assertEquals(1, intents.forEscrow(escrow.id).size, "no second intent")
            assertEquals(EscrowState.PAYOUT_UNKNOWN, state(escrow.id), "a lookup that finds nothing proves nothing")
            assertBooksBalanced()
        }

        @Test
        fun `succeeded-but-timed-out is resolved by lookup and paid exactly once`() {
            val payTo = wallet()
            simulator.script(payTo, SimulatedMode.SUCCEED_THEN_TIMEOUT)
            val escrow = releasePending(payTo)
            worker.run()
            assertEquals(EscrowState.PAYOUT_UNKNOWN, state(escrow.id))

            worker.run(asOf = later)
            val run = resolver.resolve(asOf = Instant.now())
            assertTrue(run.confirmed >= 1)

            assertEquals(EscrowState.RELEASED, state(escrow.id))
            val intent = intentFor(escrow.id)
            assertEquals(IntentStatus.SUCCEEDED, intent.status)
            assertEquals(1, simulator.submissions(reference(intent)))
            assertEquals(1, simulator.paid().count { it.reference == reference(intent) })
            assertEquals(0, inFlight(escrow.id))
            assertEquals(PayoutResolver.ACTOR, audit.history(EscrowService.ENTITY, escrow.id.toString()).last().actor)
            assertBooksBalanced()
        }

        @Test
        fun `a crash after SUBMITTED and before the call recovers as UNKNOWN without submitting`() {
            val escrow = releasePending()
            val intent = assertNotNull(worker.prepareNext(skipped = everyOtherPendingEscrow(escrow.id)))
            // The worker dies here. After a restart:
            worker.run(asOf = later)
            resolver.resolve(asOf = Instant.now())
            assertEquals(IntentStatus.SUBMITTED, intents.find(intent.id).status, "not stale yet, so left alone")

            resolver.resolve(asOf = later)
            assertEquals(IntentStatus.UNKNOWN, intents.find(intent.id).status)
            assertEquals(EscrowState.PAYOUT_UNKNOWN, state(escrow.id))
            assertEquals(0, simulator.submissions(reference(intent)), "recovery never submits")
            assertEquals(net.centimes, inFlight(escrow.id))
            assertBooksBalanced()
        }

        @Test
        fun `a crash after the provider paid and before the answer was recorded recovers without a duplicate`() {
            val escrow = releasePending()
            val intent = assertNotNull(worker.prepareNext(skipped = everyOtherPendingEscrow(escrow.id)))
            simulator.submitPayout(intent.toRequest())
            // The worker dies before recording the answer. After a restart:
            worker.run(asOf = later)
            resolver.resolve(asOf = later)

            assertEquals(EscrowState.RELEASED, state(escrow.id))
            assertEquals(IntentStatus.SUCCEEDED, intents.find(intent.id).status)
            assertEquals(1, simulator.submissions(reference(intent)))
            assertEquals(1, intents.forEscrow(escrow.id).size)
            assertEquals(0, inFlight(escrow.id))
            assertBooksBalanced()
        }

        @Test
        fun `an UNKNOWN payout the provider later reports as failed stays UNKNOWN for an operator`() {
            val escrow = releasePending()
            val intent = assertNotNull(worker.prepareNext(skipped = everyOtherPendingEscrow(escrow.id)))
            resolver.resolve(asOf = later)
            assertEquals(IntentStatus.UNKNOWN, intents.find(intent.id).status)

            simulator.script(reference(intent), SimulatedMode.FAIL)
            simulator.submitPayout(intent.toRequest()) // a late copy of the request reaches the provider and is refused
            assertEquals(ProviderStatus.FAILED, simulator.lookupPayout(reference(intent)).status)

            resolver.resolve(asOf = later)
            assertEquals(IntentStatus.UNKNOWN, intents.find(intent.id).status)
            assertEquals(EscrowState.PAYOUT_UNKNOWN, state(escrow.id))
            assertEquals(net.centimes, inFlight(escrow.id), "not returned to the seller without evidence and approval")
        }

        @Test
        fun `a pending payout stays in flight until the provider settles it`() {
            val paid = wallet()
            val refused = wallet()
            simulator.script(paid, SimulatedMode.PENDING)
            simulator.script(refused, SimulatedMode.PENDING)
            val first = releasePending(paid)
            val second = releasePending(refused)
            worker.run()
            assertEquals(EscrowState.PAYOUT_IN_FLIGHT, state(first.id))
            assertNotNull(intentFor(first.id).providerReference)

            resolver.resolve(asOf = later)
            assertEquals(EscrowState.PAYOUT_IN_FLIGHT, state(first.id), "still pending at the provider")

            simulator.settle(reference(intentFor(first.id)), succeeded = true)
            simulator.settle(reference(intentFor(second.id)), succeeded = false)
            resolver.resolve(asOf = later)
            assertEquals(EscrowState.RELEASED, state(first.id))
            assertEquals(EscrowState.RELEASE_PENDING, state(second.id), "a definitive failure of a SUBMITTED payout is reversed")
            assertEquals(net, ledger.balance(EscrowService.sellerOwed(second.id)))
            assertBooksBalanced()
        }

        @Test
        fun `a refused payout is reversed and retried after the delay, at most three times`() {
            val payTo = wallet()
            simulator.script(payTo, SimulatedMode.FAIL)
            val escrow = releasePending(payTo)
            worker.run()
            assertEquals(EscrowState.RELEASE_PENDING, state(escrow.id))
            assertEquals(net, ledger.balance(EscrowService.sellerOwed(escrow.id)), "the amount is owed again")
            assertEquals(0, inFlight(escrow.id))

            worker.run()
            assertEquals(1, intents.forEscrow(escrow.id).size, "cooling down")

            worker.run(asOf = Instant.now().plus(Duration.ofMinutes(2)))
            worker.run(asOf = Instant.now().plus(Duration.ofMinutes(4)))
            worker.run(asOf = Instant.now().plus(Duration.ofMinutes(6)))
            val attempts = intents.forEscrow(escrow.id)
            assertEquals(3, attempts.size, "stops after three attempts")
            assertTrue(attempts.all { it.status == IntentStatus.FAILED })
            assertEquals(EscrowState.RELEASE_PENDING, state(escrow.id))
            assertEquals(net, ledger.balance(EscrowService.sellerOwed(escrow.id)))
            assertBooksBalanced()
        }

        @Test
        fun `a retry after a refusal posts its own entries and succeeds`() {
            val payTo = wallet()
            simulator.script(payTo, SimulatedMode.FAIL)
            val escrow = releasePending(payTo)
            worker.run()
            simulator.script(payTo, SimulatedMode.SUCCEED)
            worker.run(asOf = Instant.now().plus(Duration.ofMinutes(2)))

            assertEquals(EscrowState.RELEASED, state(escrow.id))
            assertEquals(listOf(IntentStatus.FAILED, IntentStatus.SUCCEEDED), intents.forEscrow(escrow.id).map { it.status })
            assertEquals(
                listOf(
                    "DEPOSIT_CONFIRMED",
                    "RECEIPT_CONFIRMED",
                    "PAYOUT_SUBMITTED",
                    "PAYOUT_FAILED",
                    "PAYOUT_SUBMITTED",
                    "PAYOUT_CONFIRMED",
                ),
                ledgerKinds(escrow.id),
            )
            assertEquals(Money.ZERO, ledger.balance(EscrowService.sellerOwed(escrow.id)))
            assertEquals(0, inFlight(escrow.id))
            assertEquals(1, simulator.paid().count { it.destination == payTo })
            assertBooksBalanced()
        }

        @Test
        fun `parallel workers pay each escrow exactly once`() {
            val due = List(12) { releasePending() }
            val pool = Executors.newFixedThreadPool(4)
            try {
                pool.invokeAll(List(4) { Callable { worker.run() } }).forEach { it.get() }
            } finally {
                pool.shutdownNow()
            }
            for (escrow in due) {
                assertEquals(EscrowState.RELEASED, state(escrow.id))
                val intent = intentFor(escrow.id)
                assertEquals(1, simulator.submissions(reference(intent)))
            }
            assertBooksBalanced()
        }

        @Test
        fun `nothing is paid out when no provider is configured`() {
            val none =
                PayoutWorker(
                    tx,
                    escrows,
                    returns,
                    intents,
                    PaymentProviders(emptyList()),
                    settlement,
                    flags,
                    limits,
                    3,
                    Duration.ZERO,
                )
            val escrow = releasePending()
            assertEquals(PayoutRun(), none.run())
            assertEquals(EscrowState.RELEASE_PENDING, state(escrow.id))
            assertNull(intents.findLive(escrow.id, PayoutKind.RELEASE))
            worker.run() // pay it with the real worker so no other test finds it waiting
        }

        @Test
        fun `the refund destination is part of the immutable terms`() {
            val escrow = funded()
            val error =
                assertFails {
                    tx.executeWithoutResult {
                        jdbc
                            .sql("UPDATE agreements SET refund_destination = 'telebirr:0911999999' WHERE id = :id")
                            .param("id", escrow.agreementId)
                            .update()
                    }
                }
            assertContains(generateSequence(error) { it.cause }.mapNotNull { it.message }.joinToString(" | "), "terms are immutable")
        }

        /** Keeps [prepareNext][PayoutWorker.prepareNext] on [escrowId] when other tests left escrows waiting. */
        private fun everyOtherPendingEscrow(escrowId: UUID): MutableSet<UUID> =
            jdbc
                .sql("SELECT id FROM escrows WHERE state IN ('RELEASE_PENDING', 'REFUND_PENDING') AND id <> :id")
                .param("id", escrowId)
                .query { rs, _ -> rs.getObject(1, UUID::class.java) }
                .list()
                .toMutableSet()
    }
