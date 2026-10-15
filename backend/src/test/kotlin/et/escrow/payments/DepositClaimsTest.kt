package et.escrow.payments

import et.escrow.TestcontainersConfiguration
import et.escrow.escrow.EscrowService
import et.escrow.escrow.EscrowState
import et.escrow.escrow.EscrowView
import et.escrow.escrow.FeePayer
import et.escrow.escrow.NewAgreement
import et.escrow.escrow.Party
import et.escrow.ledger.AccountCode
import et.escrow.ledger.LedgerService
import et.escrow.ops.Approvals
import et.escrow.ops.SystemFlag
import et.escrow.ops.SystemFlags
import et.escrow.shared.Ids
import et.escrow.shared.Money
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.random.Random
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Answers each reference from a script; once the script is used up it keeps giving the last answer. */
class ScriptedVerifier : ReferenceVerifier {
    override val name = "scripted"
    private val scripts = ConcurrentHashMap<String, ConcurrentLinkedDeque<(VerificationRequest) -> VerificationOutcome>>()
    val calls = ConcurrentHashMap<String, Int>()

    fun script(
        reference: String,
        vararg answers: (VerificationRequest) -> VerificationOutcome,
    ) {
        scripts[reference] = ConcurrentLinkedDeque(answers.toList())
    }

    override fun supports(provider: String) = provider == "telebirr"

    override fun verify(request: VerificationRequest) = answer(request)

    override fun poll(
        request: VerificationRequest,
        requestId: String,
    ) = answer(request)

    private fun answer(request: VerificationRequest): VerificationOutcome {
        calls.merge(request.reference, 1, Int::plus)
        val script = scripts[request.reference] ?: return VerificationOutcome.NotVerified("not_found")
        val next = if (script.size > 1) script.pollFirst() else script.peekFirst()
        return next(request)
    }
}

@TestConfiguration(proxyBeanMethods = false)
class ScriptedVerifierConfiguration {
    @Bean
    fun scriptedVerifier() = ScriptedVerifier()
}

@SpringBootTest(
    properties = [
        "audit.anchors.enabled=false",
        "ledger.snapshots.enabled=false",
        "escrow.timers.enabled=false",
        "payments.payouts.enabled=false",
        "payments.resolver.enabled=false",
        "payments.inbox.enabled=false",
        "payments.deposit-claims.enabled=false",
        "payments.telebirr.wallet-id=test",
        "payments.telebirr.wallet-msisdn=251900000000",
        "payments.telebirr.wallet-name=Test Escrow Wallet",
        // The wallet is configured here, so the reconciliation job would find it unobserved and pause everything.
        "recon.enabled=false",
    ],
)
@Import(TestcontainersConfiguration::class, ScriptedVerifierConfiguration::class)
class DepositClaimsTest
    @Autowired
    constructor(
        private val claims: DepositClaims,
        private val verifier: ScriptedVerifier,
        private val escrows: EscrowService,
        private val ledger: LedgerService,
        private val jdbc: JdbcClient,
        private val tx: TransactionTemplate,
        private val flags: SystemFlags,
        private val approvals: Approvals,
    ) {
        private val tag = Ids.newId().toString().takeLast(12)
        private val buyer = "user:buyer-$tag"

        /** A fresh synthetic Telebirr-style reference: three letters, six letters or digits, one digit. */
        private fun reference(): String {
            val chars = ('A'..'Z') + ('0'..'9')
            return "DET" + (1..6).map { chars.random() }.joinToString("") + Random.nextInt(10)
        }

        private fun awaiting(amount: String = "1500.00"): EscrowView {
            val escrow =
                escrows.create(
                    NewAgreement(
                        buyerId = buyer,
                        sellerId = "user:seller-$tag",
                        amount = Money.parse(amount),
                        feeBasisPoints = 0,
                        feePayer = FeePayer.SELLER,
                        description = "Deposit claim",
                        deliveryDeadline = Instant.now().plus(3, ChronoUnit.DAYS),
                        inspectionHours = 48,
                        termsVersion = "2026-10-v1",
                        payoutDestination = "telebirr:0911000000",
                    ),
                    buyer,
                )
            escrows.accept(escrow.id, Party.BUYER, buyer)
            return escrows.accept(escrow.id, Party.SELLER, "user:seller-$tag")
        }

        private fun receipt(
            amount: String = "1500.00",
            receiver: String = "2519****0000",
            name: String = "Test Escrow Wallet",
            time: Instant = Instant.now(),
            first: Boolean = true,
        ): (VerificationRequest) -> VerificationOutcome =
            { request ->
                VerificationOutcome.Verified(
                    ReferenceEvidence(
                        "telebirr",
                        request.reference,
                        Money.parse(amount),
                        receiver,
                        name,
                        "Test Buyer",
                        time,
                        first,
                        SettlementMatch(matched = true, ambiguous = false),
                        """{"amount":$amount,"receiverAccount":"$receiver"}""",
                    ),
                )
            }

        private val notFound: (VerificationRequest) -> VerificationOutcome = { VerificationOutcome.NotVerified("not_found") }
        private val busy: (VerificationRequest) -> VerificationOutcome = { VerificationOutcome.Unavailable("busy", Severity.TRANSIENT) }

        private fun later(minutes: Long) = Instant.now().plus(minutes, ChronoUnit.MINUTES)

        private fun submit(
            escrow: EscrowView,
            reference: String,
        ) = claims.submit(escrow.id, reference, buyer)

        private fun walletCash(escrowId: UUID): Money {
            val net =
                jdbc
                    .sql(
                        """
                        SELECT coalesce(sum(CASE e.side WHEN 'DEBIT' THEN e.amount ELSE -e.amount END), 0)::bigint
                        FROM ledger_entries e JOIN ledger_transactions t ON t.id = e.transaction_id
                        JOIN ledger_accounts a ON a.id = e.account_id
                        WHERE t.escrow_id = :escrow AND a.code = 'asset:provider:telebirr:test'
                        """.trimIndent(),
                    ).param("escrow", escrowId)
                    .query(Long::class.java)
                    .single()
            return Money.ofCentimes(net)
        }

        private fun deposits(escrowId: UUID) =
            jdbc
                .sql("SELECT count(*) FROM ledger_transactions WHERE escrow_id = :escrow AND kind = 'DEPOSIT_CONFIRMED'")
                .param("escrow", escrowId)
                .query(Long::class.java)
                .single()

        @Test
        fun `a verified reference funds the escrow, keeping only the reference from the pasted SMS`() {
            val escrow = awaiting()
            val reference = reference()
            verifier.script(reference, receipt())
            val sms =
                "You have transferred ETB 1,500.00 to Test Escrow Wallet (2519****0000). " +
                    "Your transaction number is $reference. Balance ETB 734.12"
            val receipt = claims.submit(escrow.id, sms, buyer)
            assertEquals(ClaimStatus.PENDING, receipt.status)
            val stored = claims.find(receipt.claimId!!)
            assertEquals(reference, stored.reference)
            val raw =
                jdbc
                    .sql(
                        "SELECT row_to_json(c)::text FROM deposit_claims c WHERE id = :id",
                    ).param("id", stored.id)
                    .query(String::class.java)
                    .single()
            assertTrue("734.12" !in raw, "the payer's balance from the SMS is never stored")

            claims.processDue()
            val accepted = claims.find(stored.id)
            assertEquals(ClaimStatus.ACCEPTED, accepted.status)
            assertEquals("funded", accepted.decision)
            assertEquals(EscrowState.FUNDED, escrows.find(escrow.id).state)
            assertEquals(Money.parse("1500.00"), walletCash(escrow.id))
            assertEquals(Money.parse("1500.00"), ledger.balance(EscrowService.buyerHeld(escrow.id)))
            assertTrue(ledger.findAccount(AccountCode("asset:provider:telebirr:test")) != null)
        }

        @Test
        fun `a reference can be claimed once, ever`() {
            val first = awaiting()
            val second = awaiting()
            val reference = reference()
            assertEquals(ClaimStatus.PENDING, submit(first, reference).status)
            assertEquals(ClaimReceipt(null, ClaimStatus.REJECTED, "reference_already_claimed"), submit(second, reference))
            assertEquals(ClaimReceipt(null, ClaimStatus.REJECTED, "reference_already_claimed"), submit(first, reference.lowercase()))
            assertTrue(claims.forEscrow(second.id).isEmpty())
            assertFailsWith<InvalidReferenceException> { claims.submit(first.id, "I paid yesterday", buyer) }
        }

        @Test
        fun `a reference not found is re-checked once before it is rejected`() {
            val rejected = awaiting()
            val rejectedRef = reference()
            verifier.script(rejectedRef, notFound)
            val lateRef = reference()
            val late = awaiting()
            verifier.script(lateRef, notFound, receipt())
            val one = submit(rejected, rejectedRef).claimId!!
            val two = submit(late, lateRef).claimId!!

            claims.processDue()
            assertEquals(ClaimStatus.PENDING, claims.find(one).status)
            claims.processDue(asOf = later(1))
            assertEquals(1, verifier.calls[rejectedRef], "not re-checked before the delay")
            claims.processDue(asOf = later(3))
            assertEquals(ClaimStatus.REJECTED, claims.find(one).status)
            assertEquals("not_verified", claims.find(one).decision)
            assertEquals(EscrowState.AWAITING_DEPOSIT, escrows.find(rejected.id).state)
            assertEquals(ClaimStatus.ACCEPTED, claims.find(two).status, "the provider's receipt appeared on the re-check")
        }

        @Test
        fun `a queued verification is polled until it completes`() {
            val escrow = awaiting()
            val reference = reference()
            verifier.script(reference, { VerificationOutcome.Queued("req-$reference", Duration.ofSeconds(5)) }, receipt())
            val id = submit(escrow, reference).claimId!!
            claims.processDue()
            val verifying = claims.find(id)
            assertEquals(ClaimStatus.VERIFYING, verifying.status)
            assertEquals("req-$reference", verifying.verifyRequestId)
            claims.processDue(asOf = later(1))
            assertEquals(ClaimStatus.ACCEPTED, claims.find(id).status)
        }

        @Test
        fun `errors only delay, and a claim unresolved after 30 minutes goes to review`() {
            val escrow = awaiting()
            val reference = reference()
            verifier.script(reference, busy)
            val id = submit(escrow, reference).claimId!!
            claims.processDue()
            claims.processDue(asOf = later(5))
            val waiting = claims.find(id)
            assertEquals(ClaimStatus.PENDING, waiting.status)
            assertEquals(EscrowState.AWAITING_DEPOSIT, escrows.find(escrow.id).state)

            claims.processDue(asOf = later(31))
            val review = claims.find(id)
            assertEquals(ClaimStatus.REVIEW, review.status)
            assertEquals("unresolved", review.decision)
            assertEquals(EscrowState.DEPOSIT_REVIEW, escrows.find(escrow.id).state)
            assertEquals(Money.ZERO, walletCash(escrow.id))
        }

        @Test
        fun `failed checks reject or send to review without funding`() {
            val cases =
                listOf(
                    Triple(receipt(receiver = "2519****1111"), ClaimStatus.REJECTED, "wrong_receiver"),
                    Triple(receipt(name = "Someone Else"), ClaimStatus.REJECTED, "wrong_receiver_name"),
                    Triple(receipt(time = Instant.now().minus(2, ChronoUnit.HOURS)), ClaimStatus.REJECTED, "stale_receipt"),
                    Triple(receipt(amount = "1499.99"), ClaimStatus.REVIEW, "amount_mismatch"),
                    Triple(receipt(first = false), ClaimStatus.REVIEW, "confirmed_elsewhere"),
                )
            for ((answer, status, decision) in cases) {
                val escrow = awaiting()
                val reference = reference()
                verifier.script(reference, answer)
                val id = submit(escrow, reference).claimId!!
                claims.processDue()
                val claim = claims.find(id)
                assertEquals(status, claim.status, decision)
                assertEquals(decision, claim.decision)
                val expected = if (status == ClaimStatus.REVIEW) EscrowState.DEPOSIT_REVIEW else EscrowState.AWAITING_DEPOSIT
                assertEquals(expected, escrows.find(escrow.id).state, decision)
                assertEquals(0, deposits(escrow.id), decision)
            }
        }

        @Test
        fun `a deposit above the verify-only cap waits for the device, then needs an operator`() {
            val escrow = awaiting("2500.00")
            val reference = reference()
            verifier.script(reference, receipt(amount = "2500.00"))
            val id = submit(escrow, reference).claimId!!
            claims.processDue()
            assertEquals(ClaimStatus.PENDING, claims.find(id).status, "the device may still confirm the money")
            assertEquals(EscrowState.AWAITING_DEPOSIT, escrows.find(escrow.id).state)
            claims.processDue(asOf = later(9))
            assertEquals(1, verifier.calls[reference], "not re-verified before the wait is over")
            claims.processDue(asOf = later(11))
            assertEquals("above_verify_only_cap", claims.find(id).decision)
            assertEquals(EscrowState.DEPOSIT_REVIEW, escrows.find(escrow.id).state)
        }

        @Test
        @Tag("security")
        fun `while reconciliation has verify-only funding paused, a verified reference needs an operator`() {
            flags.makeSafe(SystemFlag.VERIFY_ONLY_FUNDING_PAUSED, "system:wallet-reconciliation", "wallet short")
            try {
                val escrow = awaiting()
                val reference = reference()
                verifier.script(reference, receipt())
                val id = submit(escrow, reference).claimId!!
                claims.processDue()
                assertEquals(ClaimStatus.PENDING, claims.find(id).status, "the device may still confirm the money")
                claims.processDue(asOf = later(11))
                assertEquals("verify_only_paused", claims.find(id).decision)
                assertEquals(EscrowState.DEPOSIT_REVIEW, escrows.find(escrow.id).state)
                assertEquals(0, deposits(escrow.id))
            } finally {
                val request =
                    approvals.request(
                        "SET_FLAG",
                        mapOf("key" to "verify_only_funding_paused", "enabled" to false),
                        "test",
                        "user:operator-maker",
                    )
                approvals.approve(request.id, "user:operator-checker")
            }
        }

        @Test
        fun `a payment for an escrow that already expired goes to review and is not funded`() {
            val escrow = awaiting()
            escrows.expireDeposit(escrow.id, "system:timers")
            val reference = reference()
            verifier.script(reference, receipt())
            val id = submit(escrow, reference).claimId!!
            claims.processDue()
            assertEquals("escrow_not_awaiting", claims.find(id).decision)
            assertEquals(EscrowState.EXPIRED, escrows.find(escrow.id).state)
            assertEquals(0, deposits(escrow.id))
        }

        @Test
        fun `two valid references for one escrow fund it once and send the overpayment to review`() {
            val escrow = awaiting()
            val first = reference()
            val second = reference()
            verifier.script(first, receipt())
            verifier.script(second, receipt())
            val a = submit(escrow, first).claimId!!
            val b = submit(escrow, second).claimId!!
            claims.processDue()
            assertEquals(setOf(ClaimStatus.ACCEPTED, ClaimStatus.REVIEW), setOf(claims.find(a).status, claims.find(b).status))
            assertEquals(1, deposits(escrow.id))
            assertEquals(EscrowState.FUNDED, escrows.find(escrow.id).state)
        }

        @Test
        fun `twenty concurrent claims of one reference across two escrows fund exactly one`() {
            val targets = listOf(awaiting(), awaiting())
            val reference = reference()
            verifier.script(reference, receipt())
            val start = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(20)
            val receipts =
                try {
                    val futures = List(20) { i -> pool.submit(Callable { start.await().let { submit(targets[i % 2], reference) } }) }
                    start.countDown()
                    futures.map { it.get() }
                } finally {
                    pool.shutdownNow()
                }
            assertEquals(1, receipts.count { it.claimId != null })
            assertEquals(19, receipts.count { it.decision == "reference_already_claimed" })
            claims.processDue()
            assertEquals(1, targets.count { escrows.find(it.id).state == EscrowState.FUNDED })
            assertEquals(1L, targets.sumOf { deposits(it.id) })
        }

        @Test
        fun `parallel processors decide each claim once`() {
            val pairs = List(12) { awaiting() to reference() }
            pairs.forEach { (escrow, reference) ->
                verifier.script(reference, receipt())
                submit(escrow, reference)
            }
            val pool = Executors.newFixedThreadPool(4)
            try {
                pool.invokeAll(List(4) { Callable { claims.processDue(batchSize = 100) } }).forEach { it.get() }
            } finally {
                pool.shutdownNow()
            }
            for ((escrow, reference) in pairs) {
                assertEquals(EscrowState.FUNDED, escrows.find(escrow.id).state)
                assertEquals(1, verifier.calls[reference], "verified once")
                assertEquals(1, deposits(escrow.id))
            }
        }

        @Test
        fun `random verifier answers never fund an escrow twice or without passing evidence`() {
            val answers =
                listOf(
                    receipt(),
                    receipt(amount = "1500.01"),
                    receipt(receiver = "2519****9999"),
                    receipt(first = false),
                    notFound,
                    busy,
                    { _: VerificationRequest -> VerificationOutcome.Unavailable("bad key", Severity.CRITICAL) },
                    { r: VerificationRequest -> VerificationOutcome.Queued("q-${r.reference}", null) },
                    { _: VerificationRequest -> error("verifier crashed") },
                )
            repeat(15) { scenario ->
                val random = Random(scenario)
                val escrowsInPlay = List(3) { awaiting() }
                val references = List(5) { reference() }
                references.forEach { ref -> verifier.script(ref, *Array(6) { answers[random.nextInt(answers.size)] }) }
                repeat(8) { submit(escrowsInPlay[random.nextInt(3)], references[random.nextInt(5)]) }
                for (minute in listOf(0L, 1L, 3L, 6L, 12L, 25L, 40L)) claims.processDue(asOf = later(minute), batchSize = 100)

                for (escrow in escrowsInPlay) {
                    val deposits = deposits(escrow.id)
                    assertTrue(deposits <= 1, "scenario $scenario: escrow funded $deposits times")
                    val accepted = claims.forEscrow(escrow.id).filter { it.status == ClaimStatus.ACCEPTED }
                    assertEquals(deposits, accepted.size.toLong(), "scenario $scenario: a deposit for every accepted claim")
                    if (deposits == 1L) assertEquals(Money.parse("1500.00"), walletCash(escrow.id))
                    assertTrue(
                        claims.forEscrow(escrow.id).none { !it.status.decided },
                        "scenario $scenario: every claim is decided by 40 minutes",
                    )
                }
            }
            assertEquals(emptyList(), ledger.auditBalances())
        }

        @Test
        fun `the database keeps claims unique, immutable once decided, and accepted only on evidence`() {
            val escrow = awaiting()
            val reference = reference()
            verifier.script(reference, notFound)
            val id = submit(escrow, reference).claimId!!

            fun rejected(
                expected: String,
                sql: String,
            ) {
                val error = assertFails { tx.executeWithoutResult { jdbc.sql(sql).param("id", id).update() } }
                assertContains(generateSequence(error) { it.cause }.mapNotNull { it.message }.joinToString(" | "), expected)
            }
            rejected("immutable", "UPDATE deposit_claims SET reference = 'DET0000000X', version = version + 1 WHERE id = :id")
            rejected(
                "deposit_claims_accepted_on_evidence",
                "UPDATE deposit_claims SET status = 'ACCEPTED', decision = 'funded', version = version + 1 WHERE id = :id",
            )
            rejected("never deleted", "DELETE FROM deposit_claims WHERE id = :id")
            claims.processDue()
            claims.processDue(asOf = later(3))
            assertEquals(ClaimStatus.REJECTED, claims.find(id).status)
            rejected(
                "already REJECTED",
                "UPDATE deposit_claims SET status = 'PENDING', decision = NULL, version = version + 1 WHERE id = :id",
            )
            assertNull(claims.find(id).verifyRequestId)
        }
    }
