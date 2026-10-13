package et.escrow.payments

import et.escrow.TestcontainersConfiguration
import et.escrow.escrow.EscrowService
import et.escrow.escrow.EscrowState
import et.escrow.escrow.EscrowView
import et.escrow.escrow.FeePayer
import et.escrow.escrow.NewAgreement
import et.escrow.escrow.Party
import et.escrow.ledger.LedgerService
import et.escrow.ops.Approvals
import et.escrow.ops.IllegalApprovalException
import et.escrow.ops.Limit
import et.escrow.ops.Limits
import et.escrow.ops.SystemFlag
import et.escrow.ops.SystemFlags
import et.escrow.shared.Ids
import et.escrow.shared.Money
import org.junit.jupiter.api.AfterEach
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
import java.util.concurrent.Executors
import kotlin.random.Random
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@SpringBootTest(
    properties = [
        "audit.anchors.enabled=false",
        "ledger.snapshots.enabled=false",
        "escrow.timers.enabled=false",
        "payments.simulated.enabled=true",
        "payments.payouts.enabled=false",
        "payments.resolver.enabled=false",
        "payments.inbox.enabled=false",
        "payments.payouts.retry-delay=PT1M",
    ],
)
@Import(TestcontainersConfiguration::class)
class PayoutControlsTest
    @Autowired
    constructor(
        private val worker: PayoutWorker,
        private val intents: PaymentIntents,
        private val providers: PaymentProviders,
        private val escrows: EscrowService,
        private val ledger: LedgerService,
        private val approvals: Approvals,
        private val flags: SystemFlags,
        private val limits: Limits,
        private val jdbc: JdbcClient,
        private val tx: TransactionTemplate,
    ) {
        private val tag = Ids.newId().toString().takeLast(12)
        private val simulator = providers.get(SimulatedProvider.NAME) as SimulatedProvider
        private val maker = "user:operator-maker"
        private val checker = "user:operator-checker"
        private val net = Money.parse("990.00")

        private fun wallet() = PayoutDestination("telebirr:09${Random.nextInt(10_000_000, 99_999_999)}")

        private fun releasePending(payTo: PayoutDestination = wallet()): EscrowView {
            val buyer = "user:buyer-$tag"
            val escrow =
                escrows.create(
                    NewAgreement(
                        buyerId = buyer,
                        sellerId = "user:seller-$tag",
                        amount = Money.parse("1000.00"),
                        feeBasisPoints = 100,
                        feePayer = FeePayer.SELLER,
                        description = "Controls",
                        deliveryDeadline = Instant.now().plus(3, ChronoUnit.DAYS),
                        inspectionHours = 48,
                        termsVersion = "2026-10-v1",
                        payoutDestination = payTo.value,
                    ),
                    buyer,
                )
            escrows.accept(escrow.id, Party.BUYER, buyer)
            escrows.accept(escrow.id, Party.SELLER, "user:seller-$tag")
            escrows.confirmDeposit(escrow.id, SimulatedProvider.NAME, "SIM-IN-${escrow.id}", Money.parse("1000.00"), "system")
            return escrows.confirmReceipt(escrow.id, buyer)
        }

        private fun state(id: UUID) = escrows.find(id).state

        private fun later() = Instant.now().plus(2, ChronoUnit.MINUTES)

        private fun setLimit(
            limit: Limit,
            value: Money,
        ) = approvals.approve(
            approvals.request("SET_LIMIT", mapOf("name" to limit.name, "value" to value.centimes), "test", maker).id,
            checker,
        )

        private fun resume() {
            if (flags.isOn(SystemFlag.PAYOUTS_PAUSED)) {
                approvals.approve(
                    approvals.request("SET_FLAG", mapOf("key" to "payouts_paused", "enabled" to false), "test", maker).id,
                    checker,
                )
            }
        }

        /** Leaves no allowance limit or pause behind for the next test. */
        @AfterEach
        fun reset() {
            resume()
            setLimit(Limit.DAILY_PAYOUT_MAX, Money.parse("1000000.00"))
            worker.run(asOf = later())
        }

        @Test
        fun `paused payouts submit nothing until a second operator resumes them`() {
            val escrow = releasePending()
            flags.pausePayouts(maker, "suspicious withdrawals")
            assertEquals(PayoutRun(paused = true), worker.run())
            assertEquals(null, worker.prepareNext(), "the check inside the payout transaction refuses too")
            assertEquals(EscrowState.RELEASE_PENDING, state(escrow.id))
            assertTrue(intents.forEscrow(escrow.id).isEmpty())

            val request = approvals.request("SET_FLAG", mapOf("key" to "payouts_paused", "enabled" to false), "cleared", maker)
            assertFailsWith<IllegalApprovalException> { approvals.approve(request.id, maker) }
            approvals.approve(request.id, checker)
            worker.run()
            assertEquals(EscrowState.RELEASED, state(escrow.id))
        }

        @Test
        fun `the daily payout limit stops payouts that would exceed it`() {
            val pending = List(3) { releasePending() }
            setLimit(Limit.DAILY_PAYOUT_MAX, limits.reservedToday() + net + net + Money.parse("10.00"))
            worker.run()
            val states = pending.map { state(it.id) }
            assertEquals(2, states.count { it == EscrowState.RELEASED })
            assertEquals(1, states.count { it == EscrowState.RELEASE_PENDING }, "the third waits for more allowance")
        }

        @Test
        fun `concurrent workers never overshoot the daily limit`() {
            val pending = List(10) { releasePending() }
            setLimit(Limit.DAILY_PAYOUT_MAX, limits.reservedToday() + Money.ofCentimes(net.centimes * 4))
            val pool = Executors.newFixedThreadPool(6)
            try {
                pool.invokeAll(List(6) { Callable { worker.run() } }).forEach { it.get() }
            } finally {
                pool.shutdownNow()
            }
            assertEquals(4, pending.count { state(it.id) == EscrowState.RELEASED })
        }

        @Test
        fun `a refused payout gives its allowance back`() {
            val payTo = wallet()
            simulator.script(payTo, SimulatedMode.FAIL)
            val escrow = releasePending(payTo)
            val before = limits.reservedToday()
            worker.run()
            assertEquals(EscrowState.RELEASE_PENDING, state(escrow.id))
            assertEquals(before, limits.reservedToday())
            simulator.script(payTo, SimulatedMode.SUCCEED)
            worker.run(asOf = later())
            assertEquals(before + net, limits.reservedToday())
        }

        @Test
        fun `an UNKNOWN payout returns to pending only with evidence and a second operator`() {
            val payTo = wallet()
            simulator.script(payTo, SimulatedMode.TIMEOUT)
            val escrow = releasePending(payTo)
            val before = limits.reservedToday()
            worker.run()
            val unknown = intents.forEscrow(escrow.id).single()
            assertEquals(IntentStatus.UNKNOWN, unknown.status)
            assertEquals(before + net, limits.reservedToday())

            assertFails("evidence is required") {
                approvals.request("PAYOUT_NOT_EXECUTED", mapOf("intentId" to unknown.id.toString(), "evidence" to " "), "x", maker)
            }
            val request =
                approvals.request(
                    "PAYOUT_NOT_EXECUTED",
                    mapOf("intentId" to unknown.id.toString(), "evidence" to "Provider history 09:00-12:00 shows no transfer"),
                    "timeout, never reached the provider",
                    maker,
                )
            assertFailsWith<IllegalApprovalException> { approvals.approve(request.id, maker) }
            approvals.approve(request.id, checker)

            val failed = intents.find(unknown.id)
            assertEquals(IntentStatus.FAILED, failed.status)
            assertEquals(EscrowState.RELEASE_PENDING, state(escrow.id))
            assertEquals(net, ledger.balance(EscrowService.sellerOwed(escrow.id)), "owed to the seller again")
            assertEquals(before, limits.reservedToday(), "allowance given back")

            simulator.script(payTo, SimulatedMode.SUCCEED)
            worker.run(asOf = later())
            assertEquals(EscrowState.RELEASED, state(escrow.id))
            assertEquals(listOf(IntentStatus.FAILED, IntentStatus.SUCCEEDED), intents.forEscrow(escrow.id).map { it.status })
        }

        @Test
        fun `an approval for one UNKNOWN payout cannot settle another`() {
            val payTo = wallet()
            simulator.script(payTo, SimulatedMode.TIMEOUT)
            val first = releasePending(payTo)
            val second = releasePending(payTo)
            worker.run()
            val one = intents.forEscrow(first.id).single()
            val two = intents.forEscrow(second.id).single()
            val approval =
                approvals.approve(
                    approvals
                        .request(
                            "PAYOUT_NOT_EXECUTED",
                            mapOf("intentId" to one.id.toString(), "evidence" to "no transfer"),
                            "x",
                            maker,
                        ).id,
                    checker,
                )
            val error =
                assertFails {
                    tx.executeWithoutResult {
                        jdbc
                            .sql(
                                """
                                UPDATE payment_intents SET status = 'FAILED', version = version + 1, resolved_by_approval = :approval
                                WHERE id = :id
                                """.trimIndent(),
                            ).param("approval", approval.id)
                            .param("id", two.id)
                            .update()
                    }
                }
            assertContains(generateSequence(error) { it.cause }.mapNotNull { it.message }.joinToString(" | "), "PAYOUT_NOT_EXECUTED")
            assertEquals(IntentStatus.UNKNOWN, intents.find(two.id).status)
            assertEquals(EscrowState.PAYOUT_UNKNOWN, state(second.id))
        }
    }
