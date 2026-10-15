package et.escrow.properties

import et.escrow.devices.LockedPayout
import et.escrow.devices.PayoutReceiptCheck
import et.escrow.devices.PayoutReceiptDecision
import et.escrow.payments.DepositMatcher
import et.escrow.payments.ReferenceEvidence
import et.escrow.shared.Money
import net.jqwik.api.Arbitraries
import net.jqwik.api.Arbitrary
import net.jqwik.api.Combinators
import net.jqwik.api.ForAll
import net.jqwik.api.Property
import net.jqwik.api.Provide
import net.jqwik.api.constraints.LongRange
import java.time.Duration
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Property-based checks of the payout receipt check (VERIFY_ET_PLAN §5): whatever Verify.ET returns, a payout is
 * confirmed only by Telebirr's receipt for its own transaction, amount, destination and wallet, after it started.
 */
class PayoutReceiptCheckProperties {
    private val now = Instant.parse("2026-10-15T12:00:00Z")
    private val payout = LockedPayout(Money.parse("4950.00"), "0912345678", now.minus(Duration.ofMinutes(3)))
    private val wallet = "Escrow Wallet"
    private val txn = "DAB1CD2EF3"

    private fun receipt(
        amount: Money = payout.amount,
        receiver: String? = "2519****5678",
        sender: String? = wallet,
        time: Instant = now.minusSeconds(60),
        reference: String = txn,
        provider: String = "telebirr",
    ) = ReferenceEvidence(provider, reference, amount, receiver, "Abebe Kebede", sender, time, true, null, "{}")

    @Property
    fun `the payout's own receipt confirms it`(
        @ForAll @LongRange(min = 1, max = 10_000_000) centimes: Long,
    ) {
        val amount = Money.ofCentimes(centimes)
        assertEquals(
            PayoutReceiptDecision.Confirmed,
            PayoutReceiptCheck.decide(receipt(amount = amount), txn, payout.copy(amount = amount), wallet, now),
        )
    }

    @Property
    fun `one centime off never confirms`(
        @ForAll @LongRange(min = -1000, max = 1000) offset: Long,
    ) {
        if (offset == 0L) return
        val decision = PayoutReceiptCheck.decide(receipt(amount = payout.amount + Money.ofCentimes(offset)), txn, payout, wallet, now)
        assertTrue(decision is PayoutReceiptDecision.Contradicts)
    }

    @Property(tries = 2000)
    fun `whatever Verify_ET says, a confirmation implies every check held`(
        @ForAll("receipts") evidence: ReferenceEvidence,
    ) {
        if (PayoutReceiptCheck.decide(evidence, txn, payout, wallet, now) != PayoutReceiptDecision.Confirmed) return
        assertEquals("telebirr", evidence.provider)
        assertEquals(txn, evidence.reference)
        assertEquals(payout.amount, evidence.amount)
        assertEquals(true, DepositMatcher.receiverMatches(evidence.receiverAccount, payout.recipient))
        assertTrue(
            evidence.senderName == null ||
                evidence.senderName
                    .split(Regex("\\s+"))
                    .joinToString(" ")
                    .equals(wallet, ignoreCase = true),
        )
        assertTrue(evidence.transactionTime >= payout.startedAt.minus(PayoutReceiptCheck.CLOCK_SKEW))
        assertTrue(evidence.transactionTime <= now.plus(PayoutReceiptCheck.CLOCK_SKEW))
    }

    @Provide
    fun receipts(): Arbitrary<ReferenceEvidence> =
        Combinators
            .combine(
                Arbitraries.of(Money.parse("4950.00"), Money.parse("4950.01"), Money.parse("49.50")),
                Arbitraries.of("2519****5678", "2519****5679", "251912345678", "0912345678", "****5678", null),
                Arbitraries.of(wallet, "escrow  wallet", "Someone Else", null),
                Arbitraries.integers().between(-60, 15).map { now.plus(Duration.ofMinutes(it.toLong())) },
                Arbitraries.of(txn, "DAB1CD2EF4"),
                Arbitraries.of("telebirr", "cbe"),
            ).`as` { amount, receiver, sender, time, reference, provider -> receipt(amount, receiver, sender, time, reference, provider) }
}
