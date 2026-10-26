package et.escrow.ops

import et.escrow.TestcontainersConfiguration
import et.escrow.audit.AuditTrail
import et.escrow.escrow.EscrowService
import et.escrow.escrow.EscrowState
import et.escrow.escrow.FeePayer
import et.escrow.escrow.NewAgreement
import et.escrow.escrow.Party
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@SpringBootTest(
    properties = [
        "audit.anchors.enabled=false",
        "ledger.snapshots.enabled=false",
        "escrow.timers.enabled=false",
        "payments.payouts.enabled=false",
        "payments.resolver.enabled=false",
        "payments.inbox.enabled=false",
        "ops.limits.escrow-amount-max=20000.00",
        "ops.limits.global-held-max=1000000.00",
    ],
)
@Import(TestcontainersConfiguration::class)
class OpsControlsTest
    @Autowired
    constructor(
        private val approvals: Approvals,
        private val flags: SystemFlags,
        private val limits: Limits,
        private val escrows: EscrowService,
        private val audit: AuditTrail,
        private val jdbc: JdbcClient,
        private val tx: TransactionTemplate,
    ) {
        private val maker = "user:operator-maker"
        private val checker = "user:operator-checker"
        private val tag = Ids.newId().toString().takeLast(12)

        private fun assertRejected(
            expected: String,
            block: () -> Unit,
        ) {
            val error = assertFails { tx.executeWithoutResult { block() } }
            assertContains(generateSequence(error) { it.cause }.mapNotNull { it.message }.joinToString(" | "), expected)
        }

        private fun resumeRequest() =
            approvals.request("SET_FLAG", mapOf("key" to "payouts_paused", "enabled" to false), "incident closed", maker)

        private fun terms(
            amount: Money,
            n: Int = 0,
        ) = NewAgreement(
            buyerId = "user:buyer-$tag-$n",
            sellerId = "user:seller-$tag-$n",
            amount = amount,
            feeBasisPoints = 0,
            feePayer = FeePayer.SELLER,
            description = "Limit test",
            deliveryDeadline = Instant.now().plus(3, ChronoUnit.DAYS),
            inspectionHours = 48,
            termsVersion = "2026-10-v1",
            payoutDestination = "telebirr:0911000000",
        )

        @Test
        fun `an approval needs a second operator, enforced by the service and the database`() {
            val request = resumeRequest()
            assertEquals(ApprovalStatus.PENDING, request.status)
            assertFailsWith<IllegalApprovalException> { approvals.approve(request.id, maker) }
            assertRejected("approval_needs_two_people") {
                jdbc
                    .sql("UPDATE approval_requests SET status = 'APPROVED', decided_by = :maker WHERE id = :id")
                    .param("maker", maker)
                    .param("id", request.id)
                    .update()
            }
            assertEquals(ApprovalStatus.PENDING, approvals.find(request.id).status)
            approvals.cancel(request.id, maker)
        }

        @Test
        fun `an approval is decided once, only the requester cancels, and requests are immutable`() {
            val request = resumeRequest()
            assertFailsWith<IllegalApprovalException> { approvals.cancel(request.id, checker) }
            assertFailsWith<IllegalApprovalException> { approvals.reject(request.id, maker, "changed my mind") }
            val rejected = approvals.reject(request.id, checker, "incident not closed")
            assertEquals(ApprovalStatus.REJECTED, rejected.status)
            assertNotNull(rejected.decidedAt)
            assertFailsWith<IllegalApprovalException> { approvals.approve(request.id, checker) }
            assertRejected("is already REJECTED") {
                jdbc.sql("UPDATE approval_requests SET status = 'APPROVED' WHERE id = :id").param("id", request.id).update()
            }
            val other = resumeRequest()
            assertRejected("immutable") {
                jdbc.sql("UPDATE approval_requests SET payload = '{}' WHERE id = :id").param("id", other.id).update()
            }
            assertRejected("never deleted") { jdbc.sql("DELETE FROM approval_requests WHERE id = :id").param("id", other.id).update() }
            approvals.cancel(other.id, maker)
            assertEquals(listOf("REQUESTED", "REJECTED"), audit.history(Approvals.ENTITY, request.id.toString()).map { it.action })
        }

        @Test
        fun `malformed or unknown requests are refused before review`() {
            assertFailsWith<UnknownApprovalActionException> { approvals.request("DROP_TABLES", emptyMap(), "x", maker) }
            assertFails { approvals.request("SET_FLAG", mapOf("key" to "nope", "enabled" to true), "x", maker) }
            assertFails {
                approvals.request(
                    "SET_FLAG",
                    mapOf("key" to "payouts_paused", "enabled" to true),
                    "pausing needs no approval",
                    maker,
                )
            }
            assertFails { approvals.request("SET_LIMIT", mapOf("name" to "ESCROW_AMOUNT_MAX", "value" to 0), "x", maker) }
            assertFails { approvals.request("SET_LIMIT", mapOf("name" to "NOT_A_LIMIT", "value" to 1), "x", maker) }
        }

        @Test
        fun `one operator can pause payouts, resuming takes two, and an approval works once`() {
            assertTrue(flags.pausePayouts(maker, "suspicious activity"))
            assertTrue(flags.isOn(SystemFlag.PAYOUTS_PAUSED))
            assertFalse(flags.pausePayouts(maker, "again"), "already paused")

            assertRejected("needs an approved SET_FLAG request") {
                jdbc.sql("UPDATE system_flags SET enabled = false, updated_by = 'x' WHERE key = 'payouts_paused'").update()
            }
            val resume = approvals.approve(resumeRequest().id, checker)
            assertFalse(flags.isOn(SystemFlag.PAYOUTS_PAUSED))

            flags.pausePayouts(maker, "second incident")
            assertRejected("system_flag_changes_approval_id_key") {
                jdbc
                    .sql("UPDATE system_flags SET enabled = false, updated_by = 'x', approval_id = :approval WHERE key = 'payouts_paused'")
                    .param("approval", resume.id)
                    .update()
            }
            assertTrue(flags.isOn(SystemFlag.PAYOUTS_PAUSED), "a used approval cannot resume payouts again")
            approvals.approve(resumeRequest().id, checker)
            assertFalse(flags.isOn(SystemFlag.PAYOUTS_PAUSED))
        }

        @Test
        fun `a pause waits for payout transactions in flight and every later one sees it`() {
            val holding = CountDownLatch(1)
            val release = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(2)
            try {
                val inFlight =
                    pool.submit {
                        tx.executeWithoutResult {
                            assertFalse(flags.lockedValue(SystemFlag.PAYOUTS_PAUSED))
                            holding.countDown()
                            release.await(10, TimeUnit.SECONDS)
                        }
                    }
                holding.await()
                val pause = pool.submit { flags.pausePayouts(maker, "kill switch") }
                Thread.sleep(300)
                assertFalse(pause.isDone, "the pause waits for the payout transaction holding the flag")
                release.countDown()
                inFlight.get()
                pause.get()
            } finally {
                pool.shutdownNow()
            }
            assertTrue(tx.execute { flags.lockedValue(SystemFlag.PAYOUTS_PAUSED) })
            approvals.approve(resumeRequest().id, checker)
        }

        @Test
        fun `limits are seeded from configuration and change only through maker-checker`() {
            assertEquals(Money.parse("20000.00"), limits.get(Limit.ESCROW_AMOUNT_MAX))
            assertRejected("can only be lowered") {
                jdbc
                    .sql(
                        "UPDATE ops_limits SET value = value + 1, updated_by = 'x', approval_id = NULL WHERE name = 'ESCROW_AMOUNT_MAX'",
                    ).update()
            }
            val other =
                approvals.approve(
                    approvals.request("SET_LIMIT", mapOf("name" to "DAILY_PAYOUT_MAX", "value" to 123_400L), "test", maker).id,
                    checker,
                )
            assertRejected("needs an approved SET_LIMIT request") {
                jdbc
                    .sql("UPDATE ops_limits SET value = 99, updated_by = 'x', approval_id = :approval WHERE name = 'DAILY_PAYOUT_MAX'")
                    .param("approval", other.id)
                    .update()
            }
            assertEquals(Money.parse("1234.00"), limits.get(Limit.DAILY_PAYOUT_MAX))
            assertRejected("never deleted") { jdbc.sql("DELETE FROM ops_limits WHERE name = 'DAILY_PAYOUT_MAX'").update() }
            approvals.approve(
                approvals.request("SET_LIMIT", mapOf("name" to "DAILY_PAYOUT_MAX", "value" to 100_000_000L), "restore", maker).id,
                checker,
            )
        }

        @Test
        fun `an escrow over the per-escrow limit cannot be created`() {
            val over = assertFailsWith<LimitExceededException> { escrows.create(terms(Money.parse("20000.01")), "user:buyer-$tag") }
            assertEquals(Limit.ESCROW_AMOUNT_MAX, over.limit)
            assertEquals(EscrowState.DRAFT, escrows.create(terms(Money.parse("20000.00")), "user:buyer-$tag").state)
        }

        @Test
        fun `an escrow cannot be accepted when its deposit would take held funds over the global limit`() {
            val cap = limits.heldAtProviders() + Money.parse("15000.00")
            approvals.approve(
                approvals.request("SET_LIMIT", mapOf("name" to "GLOBAL_HELD_MAX", "value" to cap.centimes), "test headroom", maker).id,
                checker,
            )
            val funded = escrows.create(terms(Money.parse("5000.00"), 1), "user:buyer-$tag-1")
            escrows.accept(funded.id, Party.BUYER, "user:buyer-$tag-1")
            escrows.accept(funded.id, Party.SELLER, "user:seller-$tag-1")
            escrows.confirmDeposit(funded.id, "limits_$tag", "TB-$tag-1", Money.parse("5000.00"), "system")

            val tooBig = escrows.create(terms(Money.parse("10000.01"), 2), "user:buyer-$tag-2")
            escrows.accept(tooBig.id, Party.BUYER, "user:buyer-$tag-2")
            val refused = assertFailsWith<LimitExceededException> { escrows.accept(tooBig.id, Party.SELLER, "user:seller-$tag-2") }
            assertEquals(Limit.GLOBAL_HELD_MAX, refused.limit)
            assertEquals(EscrowState.DRAFT, escrows.find(tooBig.id).state)
            assertNull(escrows.find(tooBig.id).sellerAcceptedAt, "the refused acceptance left no trace")

            val fits = escrows.create(terms(Money.parse("10000.00"), 3), "user:buyer-$tag-3")
            escrows.accept(fits.id, Party.BUYER, "user:buyer-$tag-3")
            assertEquals(EscrowState.AWAITING_DEPOSIT, escrows.accept(fits.id, Party.SELLER, "user:seller-$tag-3").state)
            approvals.approve(
                approvals.request("SET_LIMIT", mapOf("name" to "GLOBAL_HELD_MAX", "value" to 100_000_000L), "restore", maker).id,
                checker,
            )
        }

        @Test
        fun `Verify ET starts switched off and switching it on takes two people`() {
            assertFalse(flags.isOn(SystemFlag.VERIFY_ET_ENABLED))
            assertRejected("needs an approved SET_FLAG request") {
                jdbc.sql("UPDATE system_flags SET enabled = true, updated_by = 'x' WHERE key = 'verify_et_enabled'").update()
            }
            val request = approvals.request("SET_FLAG", mapOf("key" to "verify_et_enabled", "enabled" to true), "go live", maker)
            assertFailsWith<IllegalApprovalException> { approvals.approve(request.id, maker) }
            approvals.approve(request.id, checker)
            assertTrue(flags.isOn(SystemFlag.VERIFY_ET_ENABLED))
            assertTrue(flags.makeSafe(SystemFlag.VERIFY_ET_ENABLED, maker, "vendor outage"), "switching off is one person's call")
            assertFalse(flags.isOn(SystemFlag.VERIFY_ET_ENABLED))
        }

        @Test
        fun `system flag and limit histories are append-only`() {
            flags.pausePayouts(maker, "history")
            approvals.approve(resumeRequest().id, checker)
            val current = limits.get(Limit.DAILY_PAYOUT_MAX).centimes
            approvals.approve(
                approvals.request("SET_LIMIT", mapOf("name" to "DAILY_PAYOUT_MAX", "value" to current), "history", maker).id,
                checker,
            )
            for (table in listOf("system_flag_changes", "ops_limit_changes")) {
                assertRejected("append-only") { jdbc.sql("DELETE FROM $table").update() }
            }
            val changes = jdbc.sql("SELECT count(*) FROM system_flag_changes WHERE reason = 'history'").query(Long::class.java).single()
            assertEquals(1, changes)
            assertRejected("never deleted") { jdbc.sql("DELETE FROM system_flags").update() }
        }
    }
