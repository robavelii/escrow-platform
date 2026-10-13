package et.escrow.payments

import et.escrow.TestcontainersConfiguration
import et.escrow.audit.AuditTrail
import et.escrow.escrow.EscrowService
import et.escrow.escrow.FeePayer
import et.escrow.escrow.NewAgreement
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@SpringBootTest(
    properties = [
        "audit.anchors.enabled=false",
        "ledger.snapshots.enabled=false",
        "escrow.timers.enabled=false",
        "payments.simulated.enabled=true",
    ],
)
@Import(TestcontainersConfiguration::class)
class PaymentIntentsTest
    @Autowired
    constructor(
        private val intents: PaymentIntents,
        private val providers: PaymentProviders,
        private val escrows: EscrowService,
        private val audit: AuditTrail,
        private val jdbc: JdbcClient,
        private val tx: TransactionTemplate,
    ) {
        private val tag = Ids.newId().toString().takeLast(12)
        private val wallet = PayoutDestination("telebirr:0911000000")
        private val worker = "system:payout-worker"
        private val simulator = providers.get(SimulatedProvider.NAME) as SimulatedProvider

        private fun escrow(): UUID =
            escrows
                .create(
                    NewAgreement(
                        buyerId = "user:buyer-$tag",
                        sellerId = "user:seller-$tag",
                        amount = Money.parse("5000.00"),
                        feeBasisPoints = 100,
                        feePayer = FeePayer.SELLER,
                        description = "Used phone",
                        deliveryDeadline = Instant.now().plus(3, ChronoUnit.DAYS),
                        inspectionHours = 48,
                        termsVersion = "2026-10-v1",
                        payoutDestination = wallet.value,
                    ),
                    "user:buyer-$tag",
                ).id

        private fun payout(
            escrowId: UUID = escrow(),
            amount: String = "4950.00",
            kind: PayoutKind = PayoutKind.RELEASE,
        ) = NewPayout(escrowId, kind, Money.parse(amount), SimulatedProvider.NAME, wallet)

        private fun submitted(): PaymentIntent {
            val intent = intents.createPayout(payout(), worker)
            return intents.markSubmitted(intent.id, worker)
        }

        private fun assertRejected(
            expected: String,
            block: () -> Unit,
        ) {
            val error = assertFails { tx.executeWithoutResult { block() } }
            assertContains(generateSequence(error) { it.cause }.mapNotNull { it.message }.joinToString(" | "), expected)
        }

        private fun sql(
            statement: String,
            id: UUID,
        ) = jdbc
            .sql(statement)
            .param("id", id)
            .update()

        @Test
        fun `application and database transition tables are identical`() {
            val db =
                jdbc
                    .sql("SELECT from_status, to_status FROM payment_intent_transitions")
                    .query { rs, _ -> IntentStatus.valueOf(rs.getString(1)) to IntentStatus.valueOf(rs.getString(2)) }
                    .list()
                    .toSet()
            assertEquals(IntentTransitions.all(), db)
        }

        @Test
        fun `terminal statuses have no outgoing transitions and nothing leads back to submission`() {
            val terminal = IntentStatus.entries.filter { it.terminal }
            assertTrue(IntentTransitions.all().none { it.first in terminal })
            assertTrue(IntentTransitions.all().none { it.second == IntentStatus.PENDING })
            assertEquals(
                setOf(IntentStatus.PENDING),
                IntentTransitions
                    .all()
                    .filter { it.second == IntentStatus.SUBMITTED }
                    .map { it.first }
                    .toSet(),
            )
        }

        @Test
        fun `a payout runs from creation to success on the simulated provider with an audit trail`() {
            val created = intents.createPayout(payout(), worker)
            assertEquals(IntentStatus.PENDING, created.status)
            assertNull(created.submittedAt)

            val submitted = intents.markSubmitted(created.id, worker)
            assertEquals(IntentStatus.SUBMITTED, submitted.status)
            assertNotNull(submitted.submittedAt)

            val result = simulator.submitPayout(submitted.toRequest())
            val succeeded = intents.recordProviderResult(created.id, result, worker)
            assertEquals(IntentStatus.SUCCEEDED, succeeded.status)
            assertEquals(result.providerReference, succeeded.providerReference)
            assertNotNull(succeeded.completedAt)
            assertEquals(2, succeeded.version)

            val history = audit.history(PaymentIntents.ENTITY, created.id.toString())
            assertEquals(listOf("CREATED", "SUBMITTED", "SUCCEEDED"), history.map { it.action })
            assertTrue(audit.verifyChain(PaymentIntents.ENTITY, created.id.toString()).intact)
            assertTrue(history.none { "0911000000" in it.afterState.orEmpty() }, "the destination never reaches the audit trail")
        }

        @Test
        fun `succeeded-but-timed-out is recorded as unknown and resolved by lookup without resubmitting`() {
            val intent = submitted()
            simulator.script(intent.toRequest().reference, SimulatedMode.SUCCEED_THEN_TIMEOUT)
            val error = assertFailsWith<ProviderTimeoutException> { simulator.submitPayout(intent.toRequest()) }
            val unknown = intents.markUnknown(intent.id, worker, error.message!!)
            assertEquals(IntentStatus.UNKNOWN, unknown.status)

            val resolved = intents.recordProviderResult(intent.id, simulator.lookupPayout(intent.toRequest().reference), "system:resolver")
            assertEquals(IntentStatus.SUCCEEDED, resolved.status)
            assertEquals(1, simulator.paid().count { it.reference == intent.toRequest().reference })
        }

        @Test
        fun `a pending payout records its reference and settles later`() {
            val intent = submitted()
            simulator.script(intent.toRequest().reference, SimulatedMode.PENDING)
            val pending = intents.recordProviderResult(intent.id, simulator.submitPayout(intent.toRequest()), worker)
            assertEquals(IntentStatus.SUBMITTED, pending.status)
            assertNotNull(pending.providerReference)
            assertEquals(pending, intents.recordProviderResult(intent.id, simulator.lookupPayout(intent.toRequest().reference), worker))

            simulator.settle(intent.toRequest().reference, succeeded = true)
            val settled = intents.recordProviderResult(intent.id, simulator.lookupPayout(intent.toRequest().reference), worker)
            assertEquals(IntentStatus.SUCCEEDED, settled.status)
            assertEquals(pending.providerReference, settled.providerReference)
            assertEquals(
                listOf("CREATED", "SUBMITTED", "REFERENCE_RECORDED", "SUCCEEDED"),
                audit.history(PaymentIntents.ENTITY, intent.id.toString()).map { it.action },
            )
        }

        @Test
        fun `not found changes nothing and a contradicting reference is rejected`() {
            val intent = submitted()
            assertEquals(intent, intents.recordProviderResult(intent.id, ProviderResult(ProviderStatus.NOT_FOUND), worker))
            intents.recordProviderResult(intent.id, ProviderResult(ProviderStatus.PENDING, "SIM-A"), worker)
            assertFailsWith<ProviderReferenceConflictException> {
                intents.recordProviderResult(intent.id, ProviderResult(ProviderStatus.SUCCEEDED, "SIM-B"), worker)
            }
            assertEquals(IntentStatus.SUBMITTED, intents.find(intent.id).status)
        }

        @Test
        fun `a failed payout frees the slot for a new intent and a live one is reused`() {
            val escrowId = escrow()
            val first = intents.createPayout(payout(escrowId), worker)
            assertEquals(first, intents.createPayout(payout(escrowId), worker), "repeating the request returns the live intent")
            assertFailsWith<PayoutConflictException> { intents.createPayout(payout(escrowId, amount = "4949.99"), worker) }
            assertEquals(first.id, intents.findLive(escrowId, PayoutKind.RELEASE)?.id)

            intents.markSubmitted(first.id, worker)
            intents.recordProviderResult(first.id, ProviderResult(ProviderStatus.FAILED, detail = "invalid recipient"), worker)
            assertNull(intents.findLive(escrowId, PayoutKind.RELEASE))

            val second = intents.createPayout(payout(escrowId), worker)
            assertTrue(second.id != first.id)
            assertEquals(listOf(first.id, second.id), intents.forEscrow(escrowId).map { it.id })
            val refund = intents.createPayout(payout(escrowId, kind = PayoutKind.REFUND, amount = "5000.00"), worker)
            assertTrue(refund.id != second.id, "each kind has its own slot")
            assertEquals(2, intents.forEscrow(escrowId).count { it.status != IntentStatus.FAILED })
        }

        @Test
        fun `an intent withdrawn before submission fails safely, but a submitted one cannot be withdrawn`() {
            val pending = intents.createPayout(payout(), worker)
            assertEquals(IntentStatus.FAILED, intents.withdraw(pending.id, "user:operator-1", "payouts paused").status)
            val inFlight = submitted()
            assertFailsWith<IllegalIntentTransitionException> { intents.withdraw(inFlight.id, "user:operator-1", "changed mind") }
        }

        @Test
        fun `illegal status changes are rejected without side effects`() {
            val pending = intents.createPayout(payout(), worker)
            assertFailsWith<IllegalIntentTransitionException> { intents.markUnknown(pending.id, worker, "no call was made") }
            assertFailsWith<IllegalIntentTransitionException> {
                intents.recordProviderResult(pending.id, ProviderResult(ProviderStatus.SUCCEEDED, "SIM-X"), worker)
            }
            val submitted = intents.markSubmitted(pending.id, worker)
            assertFailsWith<IllegalIntentTransitionException> { intents.markSubmitted(pending.id, worker) }
            val unknown = intents.markUnknown(pending.id, worker, "timeout")
            assertFailsWith<IllegalIntentTransitionException> { intents.markSubmitted(pending.id, worker) }
            assertEquals(unknown, intents.find(pending.id))
            assertEquals(submitted.version + 1, unknown.version)
            assertFailsWith<PaymentIntentNotFoundException> { intents.markSubmitted(Ids.newId(), worker) }
        }

        @Test
        fun `providers that cannot pay are refused up front`() {
            assertFailsWith<UnknownProviderException> { intents.createPayout(payout().copy(provider = "chapa"), worker) }
            assertFailsWith<ProviderCannotPayException> {
                intents.createPayout(payout().copy(destination = PayoutDestination("card:test-0001")), worker)
            }
            assertFailsWith<ProviderCannotPayException> { intents.createPayout(payout(amount = "1000000.01"), worker) }
        }

        @Test
        fun `twenty concurrent creations for one escrow produce one intent`() {
            val escrowId = escrow()
            val start = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(20)
            val created =
                try {
                    val futures =
                        List(20) { pool.submit(Callable { start.await().let { intents.createPayout(payout(escrowId), worker) } }) }
                    start.countDown()
                    futures.map { it.get() }
                } finally {
                    pool.shutdownNow()
                }
            assertEquals(1, created.map { it.id }.toSet().size)
            assertEquals(1, intents.forEscrow(escrowId).size)
        }

        @Test
        fun `twenty concurrent submissions of one intent have exactly one winner`() {
            val intent = intents.createPayout(payout(), worker)
            val start = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(20)
            val outcomes =
                try {
                    val futures =
                        List(
                            20,
                        ) { pool.submit(Callable { start.await().let { runCatching { intents.markSubmitted(intent.id, worker) } } }) }
                    start.countDown()
                    futures.map { it.get() }
                } finally {
                    pool.shutdownNow()
                }
            assertEquals(1, outcomes.count { it.isSuccess })
            assertTrue(outcomes.filter { it.isFailure }.all { it.exceptionOrNull() is IllegalIntentTransitionException })
            assertEquals(1, audit.history(PaymentIntents.ENTITY, intent.id.toString()).count { it.action == "SUBMITTED" })
        }

        @Test
        fun `the database rejects status changes outside the state machine`() {
            val pending = intents.createPayout(payout(), worker)
            assertRejected("cannot move from PENDING to SUCCEEDED") {
                sql(
                    "UPDATE payment_intents SET status = 'SUCCEEDED', provider_reference = 'SIM-1', version = version + 1 WHERE id = :id",
                    pending.id,
                )
            }
            assertRejected("version must advance by exactly one") {
                sql("UPDATE payment_intents SET status = 'SUBMITTED' WHERE id = :id", pending.id)
            }
            val unknown = intents.markUnknown(intents.markSubmitted(pending.id, worker).id, worker, "timeout")
            assertRejected("cannot move from UNKNOWN to SUBMITTED") {
                sql("UPDATE payment_intents SET status = 'SUBMITTED', version = version + 1 WHERE id = :id", unknown.id)
            }
            assertRejected("cannot move from UNKNOWN to PENDING") {
                sql("UPDATE payment_intents SET status = 'PENDING', version = version + 1 WHERE id = :id", unknown.id)
            }
            assertRejected("payment_intents_success_has_reference") {
                sql("UPDATE payment_intents SET status = 'SUCCEEDED', version = version + 1 WHERE id = :id", unknown.id)
            }
            assertFailsWith<IllegalIntentTransitionException>("a provider's FAILED cannot settle an UNKNOWN payout") {
                intents.recordProviderResult(unknown.id, ProviderResult(ProviderStatus.FAILED), worker)
            }
            assertRejected("needs an approved PAYOUT_NOT_EXECUTED request") {
                sql("UPDATE payment_intents SET status = 'FAILED', version = version + 1 WHERE id = :id", unknown.id)
            }
            val failed = intents.recordProviderResult(submitted().id, ProviderResult(ProviderStatus.FAILED), worker)
            assertRejected("can only stay FAILED") {
                sql("UPDATE payment_intents SET provider_reference = 'SIM-LATE', version = version + 1 WHERE id = :id", failed.id)
            }
            assertRejected("must start PENDING") {
                jdbc
                    .sql(
                        """
                        INSERT INTO payment_intents (id, escrow_id, kind, amount, provider, destination, status, created_by)
                        VALUES (:id, :escrow, 'REFUND', 100, 'simulated', 'telebirr:0911000000', 'SUCCEEDED', 'x')
                        """.trimIndent(),
                    ).param("id", Ids.newId())
                    .param("escrow", failed.escrowId)
                    .update()
            }
        }

        @Test
        fun `terms, references and timestamps cannot be rewritten and intents cannot be deleted`() {
            val intent = submitted()
            assertRejected("terms are immutable") {
                sql("UPDATE payment_intents SET amount = amount + 1, version = version + 1 WHERE id = :id", intent.id)
            }
            assertRejected("terms are immutable") {
                sql("UPDATE payment_intents SET destination = 'telebirr:0911999999', version = version + 1 WHERE id = :id", intent.id)
            }
            assertRejected("never deleted") { sql("DELETE FROM payment_intents WHERE id = :id", intent.id) }
            assertRejected("append-only") { jdbc.sql("TRUNCATE payment_intents CASCADE").update() }
            assertRejected("append-only") { jdbc.sql("DELETE FROM payment_intent_transitions").update() }

            intents.recordProviderResult(intent.id, ProviderResult(ProviderStatus.PENDING, "SIM-$tag"), worker)
            assertRejected("already has a provider reference") {
                sql("UPDATE payment_intents SET provider_reference = 'SIM-OTHER', version = version + 1 WHERE id = :id", intent.id)
            }

            tx.executeWithoutResult {
                sql(
                    """
                    UPDATE payment_intents SET status = 'SUCCEEDED', submitted_at = '2000-01-01', completed_at = '2000-01-01',
                           version = version + 1
                    WHERE id = :id
                    """.trimIndent(),
                    intent.id,
                )
            }
            val done = intents.find(intent.id)
            assertEquals(intent.submittedAt, done.submittedAt, "submission time is kept by the database")
            assertTrue(done.completedAt!! > done.submittedAt!!, "completion time is set by the database")
        }

        @Test
        fun `one live intent per escrow and kind and one intent per provider reference, enforced by the database`() {
            val first = submitted()
            assertRejected("payment_intents_one_live_per_escrow_kind") {
                jdbc
                    .sql(
                        """
                        INSERT INTO payment_intents (id, escrow_id, kind, amount, provider, destination, status, created_by)
                        VALUES (:id, :escrow, 'RELEASE', 100, 'simulated', 'telebirr:0911000000', 'PENDING', 'x')
                        """.trimIndent(),
                    ).param("id", Ids.newId())
                    .param("escrow", first.escrowId)
                    .update()
            }
            intents.recordProviderResult(first.id, ProviderResult(ProviderStatus.SUCCEEDED, "SIM-DUP-$tag"), worker)
            val second = submitted()
            assertRejected("payment_intents_provider_provider_reference_key") {
                sql(
                    """
                    UPDATE payment_intents SET status = 'SUCCEEDED', provider_reference = 'SIM-DUP-$tag', version = version + 1
                    WHERE id = :id
                    """.trimIndent(),
                    second.id,
                )
            }
        }
    }
