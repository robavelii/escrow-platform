package et.escrow.properties

import et.escrow.escrow.EscrowState
import et.escrow.payments.DepositMatcher
import et.escrow.payments.MatchContext
import et.escrow.payments.MatchDecision
import et.escrow.payments.ReceivingWallet
import et.escrow.payments.ReferenceEvidence
import et.escrow.payments.SettlementMatch
import et.escrow.payments.TransactionReference
import et.escrow.shared.Money
import net.jqwik.api.Arbitraries
import net.jqwik.api.Arbitrary
import net.jqwik.api.Combinators
import net.jqwik.api.ForAll
import net.jqwik.api.Property
import net.jqwik.api.Provide
import net.jqwik.api.constraints.IntRange
import net.jqwik.api.constraints.LongRange
import java.time.Duration
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Property-based checks of the deposit-by-reference funding rules (VERIFY_ET_PLAN §4): whatever the verifier returns,
 * an escrow is funded only by a receipt that passes every check.
 */
class DepositMatcherProperties {
    private val wallet = ReceivingWallet("main", "251900000000", "Test Escrow Wallet")
    private val now = Instant.parse("2026-10-13T12:00:00Z")
    private val since = now.minus(Duration.ofHours(1))

    private fun evidence(
        amount: Money,
        time: Instant = now.minusSeconds(60),
        receiver: String? = "2519****0000",
        name: String? = "Test Escrow Wallet",
        first: Boolean? = true,
        match: SettlementMatch? = SettlementMatch(matched = true, ambiguous = false),
        provider: String = "telebirr",
    ) = ReferenceEvidence(provider, "DET1AB2C3D", amount, receiver, name, "Test Buyer", time, first, match, "{}")

    private fun context(
        deposit: Money,
        cap: Money = Money.parse("2000.00"),
        state: EscrowState = EscrowState.AWAITING_DEPOSIT,
    ) = MatchContext(state, deposit, since, wallet, cap, now)

    @Property
    fun `a receipt that passes every check funds the escrow`(
        @ForAll @LongRange(min = 1, max = 200_000) centimes: Long,
    ) {
        val amount = Money.ofCentimes(centimes)
        assertEquals(MatchDecision.Fund, DepositMatcher.decide(evidence(amount), context(amount)))
    }

    @Property
    fun `any single failed check prevents funding`(
        @ForAll @LongRange(min = 2, max = 200_000) centimes: Long,
        @ForAll("defects") defect: Defect,
    ) {
        val amount = Money.ofCentimes(centimes)
        val (receipt, ctx) = defect.apply(evidence(amount), context(amount))
        assertNotEquals(MatchDecision.Fund, DepositMatcher.decide(receipt, ctx), defect.name)
    }

    @Property(tries = 2000)
    fun `whatever the verifier says, funding implies every check held`(
        @ForAll("receipts") receipt: ReferenceEvidence,
        @ForAll("contexts") ctx: MatchContext,
    ) {
        if (DepositMatcher.decide(receipt, ctx) != MatchDecision.Fund) return
        assertEquals(ctx.deposit, receipt.amount)
        assertTrue(receipt.amount <= ctx.verifyOnlyCap)
        assertEquals(EscrowState.AWAITING_DEPOSIT, ctx.escrowState)
        assertEquals(true, receipt.firstConfirmation)
        assertEquals("telebirr", receipt.provider)
        assertTrue(receipt.transactionTime >= ctx.awaitingSince!!.minus(DepositMatcher.CLOCK_SKEW))
        assertTrue(receipt.transactionTime <= ctx.now.plus(DepositMatcher.CLOCK_SKEW))
        assertTrue(receipt.settlementMatch?.let { it.matched && !it.ambiguous } ?: true)
        assertTrue(DepositMatcher.receiverMatches(receipt.receiverAccount, wallet.msisdn) != false)
        assertTrue(DepositMatcher.receiverMatches(receipt.receiverAccount, wallet.msisdn) == true || receipt.settlementMatch != null)
    }

    @Property
    fun `a masked receiver matches our number on its visible digits and nothing else`(
        @ForAll @LongRange(min = 0, max = 4095) mask: Long,
        @ForAll @IntRange(min = 0, max = 11) position: Int,
        @ForAll @IntRange(min = 1, max = 9) shift: Int,
    ) {
        val number = wallet.msisdn
        val shown = number.mapIndexed { i, c -> if (mask and (1L shl i) != 0L) '*' else c }.joinToString("")
        val visible = shown.indices.filter { shown[it] != '*' }
        val result = DepositMatcher.receiverMatches(shown, number)
        if (visible.size < 6) {
            assertEquals(null, result, shown)
            return
        }
        assertEquals(true, result, shown)
        if (position in visible) {
            val wrong = shown.toCharArray().also { it[position] = '0' + (it[position] - '0' + shift) % 10 }.concatToString()
            assertEquals(false, DepositMatcher.receiverMatches(wrong, number), wrong)
        }
    }

    @Property
    fun `the reference is found in a pasted SMS and nothing else is mistaken for it`(
        @ForAll("references") reference: String,
        @ForAll @LongRange(min = 100, max = 99_999_999) balance: Long,
    ) {
        val sms =
            "Dear Customer, You have transferred ETB 5,000.00 to Test Escrow Wallet (2519****0000) on 13/10/2026. " +
                "Your transaction number is $reference. Your current balance is ETB ${balance / 100}.${balance % 100}. " +
                "Call 127 for help. https://transactioninfo.ethiotelecom.et/receipt/$reference"
        assertEquals(reference, TransactionReference.extract(sms))
        assertEquals(reference, TransactionReference.extract(" ${reference.lowercase()} "))
        assertEquals(null, TransactionReference.extract("ETB 5000 sent to 0911000000 balance 1234567890"))
    }

    enum class Defect {
        AMOUNT_ONE_CENTIME_SHORT,
        AMOUNT_ONE_CENTIME_OVER,
        ESCROW_ALREADY_FUNDED,
        ESCROW_EXPIRED,
        CONFIRMED_BEFORE,
        CONFIRMATION_UNKNOWN,
        BEFORE_AWAITING,
        FROM_THE_FUTURE,
        WRONG_RECEIVER_DIGIT,
        SAME_DIGITS_OTHER_NAME,
        VERIFIER_DID_NOT_MATCH,
        AMBIGUOUS_MATCH,
        RECEIVER_UNKNOWN,
        ABOVE_CAP,
        OTHER_PROVIDER,
        ;

        fun apply(
            receipt: ReferenceEvidence,
            ctx: MatchContext,
        ): Pair<ReferenceEvidence, MatchContext> =
            when (this) {
                AMOUNT_ONE_CENTIME_SHORT -> receipt.copy(amount = receipt.amount - Money.ofCentimes(1)) to ctx
                AMOUNT_ONE_CENTIME_OVER -> receipt.copy(amount = receipt.amount + Money.ofCentimes(1)) to ctx
                ESCROW_ALREADY_FUNDED -> receipt to ctx.copy(escrowState = EscrowState.FUNDED)
                ESCROW_EXPIRED -> receipt to ctx.copy(escrowState = EscrowState.EXPIRED)
                CONFIRMED_BEFORE -> receipt.copy(firstConfirmation = false) to ctx
                CONFIRMATION_UNKNOWN -> receipt.copy(firstConfirmation = null) to ctx
                BEFORE_AWAITING -> receipt.copy(transactionTime = ctx.awaitingSince!!.minus(Duration.ofMinutes(6))) to ctx
                FROM_THE_FUTURE -> receipt.copy(transactionTime = ctx.now.plus(Duration.ofMinutes(6))) to ctx
                WRONG_RECEIVER_DIGIT -> receipt.copy(receiverAccount = "2519****0001") to ctx
                SAME_DIGITS_OTHER_NAME -> receipt.copy(receiverName = "Someone Else") to ctx
                VERIFIER_DID_NOT_MATCH -> receipt.copy(settlementMatch = SettlementMatch(matched = false, ambiguous = false)) to ctx
                AMBIGUOUS_MATCH -> receipt.copy(settlementMatch = SettlementMatch(matched = true, ambiguous = true)) to ctx
                RECEIVER_UNKNOWN -> receipt.copy(receiverAccount = null, settlementMatch = null) to ctx
                ABOVE_CAP -> receipt to ctx.copy(verifyOnlyCap = receipt.amount - Money.ofCentimes(1))
                OTHER_PROVIDER -> receipt.copy(provider = "cbe") to ctx
            }
    }

    @Provide
    fun defects(): Arbitrary<Defect> = Arbitraries.of(Defect::class.java)

    @Provide
    fun references(): Arbitrary<String> {
        val letters = Arbitraries.strings().withCharRange('A', 'Z').ofLength(3)
        val mixed =
            Arbitraries
                .strings()
                .withCharRange('A', 'Z')
                .withCharRange('0', '9')
                .ofLength(6)
        val digit = Arbitraries.integers().between(0, 9)
        return Combinators.combine(letters, mixed, digit).`as` { l, m, d -> l + m + d }
    }

    @Provide
    fun receipts(): Arbitrary<ReferenceEvidence> =
        Combinators
            .combine(
                Arbitraries.longs().between(1, 300_000).map(Money::ofCentimes),
                Arbitraries.integers().between(-180, 30).map { now.plus(Duration.ofMinutes(it.toLong())) },
                Arbitraries.of("2519****0000", "2519****0001", "251900000000", "0900000000", "****0000", null),
                Arbitraries.of("Test Escrow Wallet", "test  escrow wallet", "Someone Else", null),
                Arbitraries.of(true, false).injectNull(0.2),
                Arbitraries.of(SettlementMatch(true, false), SettlementMatch(false, false), SettlementMatch(true, true)).injectNull(0.3),
                Arbitraries.of("telebirr", "cbe"),
            ).`as` { amount, time, receiver, name, first, match, provider ->
                evidence(amount, time, receiver, name, first, match, provider)
            }

    @Provide
    fun contexts(): Arbitrary<MatchContext> =
        Combinators
            .combine(
                Arbitraries.longs().between(1, 300_000).map(Money::ofCentimes),
                Arbitraries.longs().between(1, 300_000).map(Money::ofCentimes),
                Arbitraries.of(EscrowState.AWAITING_DEPOSIT, EscrowState.AWAITING_DEPOSIT, EscrowState.FUNDED, EscrowState.EXPIRED),
            ).`as` { deposit, cap, state -> context(deposit, cap, state) }
}
