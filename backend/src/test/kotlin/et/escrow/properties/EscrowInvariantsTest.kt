package et.escrow.properties

import et.escrow.TestcontainersConfiguration
import et.escrow.audit.AuditTrail
import et.escrow.escrow.EscrowEvent
import et.escrow.escrow.EscrowException
import et.escrow.escrow.EscrowService
import et.escrow.escrow.EscrowState
import et.escrow.escrow.EscrowTimers
import et.escrow.escrow.EscrowTransitions
import et.escrow.escrow.EscrowView
import et.escrow.escrow.FeePayer
import et.escrow.escrow.NewAgreement
import et.escrow.escrow.Party
import et.escrow.ledger.AccountCode
import et.escrow.ledger.LedgerService
import et.escrow.shared.Ids
import et.escrow.shared.Money
import et.escrow.shared.sum
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Model-based randomized test of the whole escrow core.
 *
 * Random sequences of commands (including illegal ones) run against the real services and PostgreSQL. After every
 * command the outcome must match an independent model built on [EscrowTransitions]; after every scenario all ledger,
 * balance and audit invariants must hold. A concurrent phase then fires random commands from many threads and the
 * global invariants are checked again. Failures print the seed that reproduces them.
 */
@SpringBootTest(
    properties = [
        "audit.anchors.enabled=false",
        "ledger.snapshots.enabled=false",
        "escrow.timers.enabled=false",
        "escrow.deposit-window=PT1H",
        // Limits are exercised elsewhere; here they must never interfere with the random amounts.
        "ops.limits.escrow-amount-max=10000000.00",
        "ops.limits.global-held-max=100000000000.00",
    ],
)
@Import(TestcontainersConfiguration::class)
class EscrowInvariantsTest
    @Autowired
    constructor(
        private val escrows: EscrowService,
        private val timers: EscrowTimers,
        private val ledger: LedgerService,
        private val audit: AuditTrail,
        private val jdbc: JdbcClient,
    ) {
        private enum class Command {
            ACCEPT_BUYER,
            ACCEPT_SELLER,
            DEPOSIT,
            DEPOSIT_WRONG_AMOUNT,
            FLAG_MISMATCH,
            DELIVER,
            CONFIRM,
            DISPUTE,
            RESOLVE_RELEASE,
            RESOLVE_REFUND,
            AGREE_REFUND,
            CANCEL,
            EXPIRE,
            INSPECTION,
            FIRE_TIMERS,
            WRONG_ACTOR,
        }

        /** Independent model of one escrow, driven only by [EscrowTransitions] and the documented acceptance rule. */
        private class Model(
            val view: EscrowView,
        ) {
            var state = EscrowState.DRAFT
            var buyerAccepted = false
            var sellerAccepted = false
            var funded = false
            val pendingTimers = mutableListOf<EscrowEvent>()

            fun enter(next: EscrowState) {
                state = next
                if (next == EscrowState.AWAITING_DEPOSIT) pendingTimers += EscrowEvent.DEPOSIT_DEADLINE_PASSED
                if (next == EscrowState.DELIVERED) pendingTimers += EscrowEvent.INSPECTION_ELAPSED
                if (next == EscrowState.FUNDED) funded = true
            }
        }

        private val commandEvent =
            mapOf(
                Command.DEPOSIT to EscrowEvent.DEPOSIT_CONFIRMED,
                Command.FLAG_MISMATCH to EscrowEvent.DEPOSIT_MISMATCH,
                Command.DELIVER to EscrowEvent.DELIVERED,
                Command.CONFIRM to EscrowEvent.RECEIPT_CONFIRMED,
                Command.DISPUTE to EscrowEvent.DISPUTE_OPENED,
                Command.RESOLVE_RELEASE to EscrowEvent.RESOLVED_RELEASE,
                Command.RESOLVE_REFUND to EscrowEvent.RESOLVED_REFUND,
                Command.AGREE_REFUND to EscrowEvent.REFUND_AGREED,
                Command.CANCEL to EscrowEvent.CANCELLED,
                Command.EXPIRE to EscrowEvent.DEPOSIT_DEADLINE_PASSED,
                Command.INSPECTION to EscrowEvent.INSPECTION_ELAPSED,
            )

        @Test
        fun `random command sequences match the model and preserve every invariant`() {
            val seeds = listOf(1L, 2L, 3L, 42L, 2026L, System.nanoTime())
            val visited = mutableSetOf<EscrowState>()
            for (seed in seeds) {
                try {
                    visited += runScenario(seed, escrowCount = 8, steps = 120)
                } catch (e: Throwable) {
                    throw AssertionError("scenario failed for seed $seed: ${e.message}", e)
                }
            }
            // Guard against a generator that only ever produces rejected commands.
            val mustReach =
                setOf(
                    EscrowState.AWAITING_DEPOSIT,
                    EscrowState.DEPOSIT_REVIEW,
                    EscrowState.FUNDED,
                    EscrowState.DELIVERED,
                    EscrowState.DISPUTED,
                    EscrowState.RELEASE_PENDING,
                    EscrowState.REFUND_PENDING,
                    EscrowState.CANCELLED,
                    EscrowState.EXPIRED,
                )
            assertEquals(emptySet(), mustReach - visited, "states never reached by the generated scenarios")
        }

        @Test
        fun `concurrent random commands preserve every global invariant`() {
            val random = Random(7)
            val tag = Ids.newId().toString().takeLast(12)
            val created = List(10) { create(tag, random) }
            val pool = Executors.newFixedThreadPool(8)
            try {
                pool
                    .invokeAll(
                        List(8) { worker ->
                            Callable {
                                val r = Random(1000L + worker)
                                repeat(60) {
                                    val view = created[r.nextInt(created.size)]
                                    runCatching { execute(Command.entries[r.nextInt(Command.entries.size)], view, tag) }
                                        .onFailure { if (it !is EscrowException) throw it }
                                }
                            }
                        },
                    ).forEach { it.get() }
            } finally {
                pool.shutdownNow()
            }
            assertGlobalInvariants()
            for (view in created) assertLedgerMatchesState(view, escrows.find(view.id).state, everFunded = null)
        }

        /** Runs one scenario and returns every state any escrow passed through. */
        private fun runScenario(
            seed: Long,
            escrowCount: Int,
            steps: Int,
        ): Set<EscrowState> {
            val visited = mutableSetOf<EscrowState>()
            val random = Random(seed)
            val tag = Ids.newId().toString().takeLast(12)
            val models = List(escrowCount) { Model(create(tag, random)) }
            val feesBefore = feeBalance()

            repeat(steps) { step ->
                val model = models[random.nextInt(models.size)]
                val command = pickCommand(model, random)
                val outcome = runCatching { execute(command, model.view, tag) }
                outcome.exceptionOrNull()?.let { if (it !is EscrowException) throw it }
                applyToModel(command, model, models, outcome.isSuccess, step)
                for (m in models) {
                    val actual = escrows.find(m.view.id).state
                    visited += actual
                    if (actual !=
                        m.state
                    ) {
                        fail("step $step $command on ${model.view.id}: escrow ${m.view.id} is $actual, model says ${m.state}")
                    }
                }
            }

            assertGlobalInvariants()
            for (m in models) assertLedgerMatchesState(m.view, m.state, m.funded)
            val releasedFees = models.filter { it.state == EscrowState.RELEASE_PENDING }.map { it.view.settlement.fee }.sum()
            assertEquals(feesBefore + releasedFees, feeBalance(), "platform fees equal the fees of released escrows")
            val deposits = models.filter { it.funded }.map { it.view.settlement.deposit }.sum()
            assertEquals(deposits, balanceOrZero(AccountCode("asset:provider:prop_$tag")), "provider cash equals verified deposits")
            return visited
        }

        /**
         * 75% of the time a command the model says is legal, so scenarios reach deep states (disputes, refunds);
         * otherwise any command, so rejections keep being exercised.
         */
        private fun pickCommand(
            model: Model,
            random: Random,
        ): Command {
            val legal =
                Command.entries.filter { command ->
                    when (command) {
                        Command.ACCEPT_BUYER -> model.state == EscrowState.DRAFT && !model.buyerAccepted
                        Command.ACCEPT_SELLER -> model.state == EscrowState.DRAFT && !model.sellerAccepted
                        // Firing timers expires every escrow still awaiting its deposit, so it only comes from the uniform pick.
                        Command.FIRE_TIMERS, Command.DEPOSIT_WRONG_AMOUNT, Command.WRONG_ACTOR -> false
                        else -> EscrowTransitions.next(model.state, commandEvent.getValue(command)) != null
                    }
                }
            return if (legal.isNotEmpty() && random.nextDouble() < 0.75) {
                legal[random.nextInt(legal.size)]
            } else {
                Command.entries[random.nextInt(Command.entries.size)]
            }
        }

        private fun applyToModel(
            command: Command,
            model: Model,
            all: List<Model>,
            succeeded: Boolean,
            step: Int,
        ) {
            fun expect(allowed: Boolean) {
                if (allowed != succeeded) fail("step $step: $command in ${model.state} expected ${if (allowed) "success" else "rejection"}")
            }
            when (command) {
                Command.ACCEPT_BUYER, Command.ACCEPT_SELLER -> {
                    expect(model.state == EscrowState.DRAFT)
                    if (succeeded) {
                        if (command == Command.ACCEPT_BUYER) model.buyerAccepted = true else model.sellerAccepted = true
                        if (model.buyerAccepted && model.sellerAccepted) model.enter(EscrowState.AWAITING_DEPOSIT)
                    }
                }
                Command.DEPOSIT_WRONG_AMOUNT, Command.WRONG_ACTOR -> expect(false)
                Command.FIRE_TIMERS -> {
                    expect(true)
                    for (m in all) {
                        val due = m.pendingTimers.toList()
                        m.pendingTimers.clear()
                        for (event in due) EscrowTransitions.next(m.state, event)?.let(m::enter)
                    }
                }
                else -> {
                    val next = EscrowTransitions.next(model.state, commandEvent.getValue(command))
                    expect(next != null)
                    if (succeeded) model.enter(next!!)
                }
            }
        }

        private fun execute(
            command: Command,
            view: EscrowView,
            tag: String,
        ): Any =
            when (command) {
                Command.ACCEPT_BUYER -> escrows.accept(view.id, Party.BUYER, view.buyerId)
                Command.ACCEPT_SELLER -> escrows.accept(view.id, Party.SELLER, view.sellerId)
                Command.DEPOSIT -> escrows.confirmDeposit(view.id, "prop_$tag", "TB-${Ids.newId()}", view.settlement.deposit, "system")
                Command.DEPOSIT_WRONG_AMOUNT ->
                    escrows.confirmDeposit(view.id, "prop_$tag", "TB-x", view.settlement.deposit + Money.ofCentimes(1), "system")
                Command.FLAG_MISMATCH -> escrows.flagDepositMismatch(view.id, "system", "random")
                Command.DELIVER -> escrows.markDelivered(view.id, view.sellerId)
                Command.CONFIRM -> escrows.confirmReceipt(view.id, view.buyerId)
                Command.DISPUTE -> escrows.openDispute(view.id, view.buyerId, "random")
                Command.RESOLVE_RELEASE -> escrows.resolveDispute(view.id, "operator:prop", true, "random")
                Command.RESOLVE_REFUND -> escrows.resolveDispute(view.id, "operator:prop", false, "random")
                Command.AGREE_REFUND -> escrows.agreeRefund(view.id, "operator:prop", "random")
                Command.CANCEL -> escrows.cancel(view.id, view.buyerId)
                Command.EXPIRE -> escrows.expireDeposit(view.id, "system")
                Command.INSPECTION -> escrows.inspectionElapsed(view.id, "system")
                Command.FIRE_TIMERS -> timers.fireDue(asOf = Instant.now().plus(30, ChronoUnit.DAYS))
                Command.WRONG_ACTOR -> escrows.confirmReceipt(view.id, view.sellerId)
            }

        private fun create(
            tag: String,
            random: Random,
        ): EscrowView {
            val id = Ids.newId().toString().takeLast(8)
            return escrows.create(
                NewAgreement(
                    buyerId = "user:b-$tag-$id",
                    sellerId = "user:s-$tag-$id",
                    amount = Money.ofCentimes(random.nextLong(1, 10_000_000)),
                    feeBasisPoints = random.nextInt(0, 1_001),
                    feePayer = if (random.nextBoolean()) FeePayer.BUYER else FeePayer.SELLER,
                    description = "property test",
                    deliveryDeadline = Instant.now().plus(3, ChronoUnit.DAYS),
                    inspectionHours = random.nextInt(1, 73),
                    termsVersion = "prop",
                    payoutDestination = "telebirr:09$id",
                ),
                "user:b-$tag-$id",
            )
        }

        private fun feeBalance(): Money = balanceOrZero(AccountCode(EscrowService.FEE_ACCOUNT))

        /** Accounts are opened on first use, so one a scenario never touched does not exist yet. */
        private fun balanceOrZero(code: AccountCode): Money = if (ledger.findAccount(code) == null) Money.ZERO else ledger.balance(code)

        private fun assertGlobalInvariants() {
            val unbalanced =
                jdbc
                    .sql(
                        """
                        SELECT count(*) FROM (
                            SELECT transaction_id FROM ledger_entries GROUP BY transaction_id
                            HAVING sum(CASE side WHEN 'DEBIT' THEN amount ELSE -amount END) <> 0 OR count(*) < 2
                        ) t
                        """.trimIndent(),
                    ).query(Long::class.java)
                    .single()
            assertEquals(0, unbalanced, "every ledger transaction balances")
            assertEquals(emptyList(), ledger.auditBalances(), "maintained balances equal full recomputation")
            val negative = jdbc.sql("SELECT count(*) FROM ledger_account_balances WHERE balance < 0").query(Long::class.java).single()
            assertEquals(0, negative, "no running balance is negative")
            val total =
                jdbc
                    .sql("SELECT coalesce(sum(CASE side WHEN 'DEBIT' THEN amount ELSE -amount END), 0)::bigint FROM ledger_entries")
                    .query(Long::class.java)
                    .single()
            assertEquals(0, total, "debits equal credits across the whole ledger")
            assertEquals(emptyList(), audit.verifyAllChains(), "every audit chain is intact")
        }

        /** [everFunded] is null when the test does not track it; the check then uses the state alone. */
        private fun assertLedgerMatchesState(
            view: EscrowView,
            state: EscrowState,
            everFunded: Boolean?,
        ) {
            val held = ledger.balance(EscrowService.buyerHeld(view.id))
            val owed = ledger.balance(EscrowService.sellerOwed(view.id))
            val refund = ledger.balance(EscrowService.refundOwed(view.id))
            val s = view.settlement
            val expected: Triple<Money, Money, Money> =
                when (state) {
                    EscrowState.FUNDED, EscrowState.DELIVERED, EscrowState.DISPUTED -> Triple(s.deposit, Money.ZERO, Money.ZERO)
                    EscrowState.RELEASE_PENDING -> Triple(Money.ZERO, s.sellerNet, Money.ZERO)
                    EscrowState.REFUND_PENDING -> Triple(Money.ZERO, Money.ZERO, s.deposit)
                    EscrowState.DRAFT, EscrowState.AWAITING_DEPOSIT, EscrowState.DEPOSIT_REVIEW,
                    EscrowState.CANCELLED, EscrowState.EXPIRED,
                    -> Triple(Money.ZERO, Money.ZERO, Money.ZERO)
                    else -> error("state $state is not reachable without the payout worker")
                }
            assertEquals(expected, Triple(held, owed, refund), "ledger for ${view.id} in $state")
            if (everFunded == false) assertTrue(state !in setOf(EscrowState.RELEASE_PENDING, EscrowState.REFUND_PENDING))
        }
    }
