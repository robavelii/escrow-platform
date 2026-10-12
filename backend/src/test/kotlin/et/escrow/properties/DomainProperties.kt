package et.escrow.properties

import et.escrow.audit.Merkle
import et.escrow.escrow.FeePayer
import et.escrow.escrow.Settlement
import et.escrow.shared.Money
import net.jqwik.api.Arbitraries
import net.jqwik.api.Arbitrary
import net.jqwik.api.ForAll
import net.jqwik.api.Property
import net.jqwik.api.Provide
import net.jqwik.api.constraints.IntRange
import net.jqwik.api.constraints.LongRange
import net.jqwik.api.constraints.Size
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Property-based checks of the pure domain rules, over thousands of generated inputs per property. */
class DomainProperties {
    private val bound = 1_000_000_000_000L

    @Property
    fun `money addition is commutative and associative`(
        @ForAll @LongRange(min = -1_000_000_000_000, max = 1_000_000_000_000) a: Long,
        @ForAll @LongRange(min = -1_000_000_000_000, max = 1_000_000_000_000) b: Long,
        @ForAll @LongRange(min = -1_000_000_000_000, max = 1_000_000_000_000) c: Long,
    ) {
        val (x, y, z) = listOf(a, b, c).map(Money::ofCentimes)
        assertEquals(x + y, y + x)
        assertEquals((x + y) + z, x + (y + z))
        assertEquals(x, x + y - y)
    }

    @Property
    fun `formatting then parsing returns the same amount`(
        @ForAll @LongRange(min = -1_000_000_000_000, max = 1_000_000_000_000) centimes: Long,
    ) {
        val money = Money.ofCentimes(centimes)
        assertEquals(money, Money.parse(money.toPlainString()))
    }

    @Property
    fun `a fee never exceeds the amount and fee plus net is exact`(
        @ForAll @LongRange(min = 0, max = 1_000_000_000_000) centimes: Long,
        @ForAll @IntRange(min = 0, max = 10_000) bps: Int,
    ) {
        val gross = Money.ofCentimes(centimes)
        val fee = gross.basisPoints(bps)
        assertTrue(!fee.isNegative && fee <= gross)
        assertEquals(gross, fee + (gross - fee))
        assertTrue(bound > 0)
    }

    @Property
    fun `settlement deposit always equals seller net plus fee`(
        @ForAll @LongRange(min = 1, max = 1_000_000_000_000) centimes: Long,
        @ForAll @IntRange(min = 0, max = 10_000) bps: Int,
        @ForAll payer: FeePayer,
    ) {
        val s = Settlement.of(Money.ofCentimes(centimes), bps, payer)
        assertEquals(s.deposit, s.sellerNet + s.fee)
        assertTrue(!s.sellerNet.isNegative && !s.fee.isNegative)
        when (payer) {
            FeePayer.BUYER -> assertEquals(Money.ofCentimes(centimes), s.sellerNet)
            FeePayer.SELLER -> assertEquals(Money.ofCentimes(centimes), s.deposit)
        }
    }

    @Property
    fun `changing any one leaf changes the Merkle root`(
        @ForAll("hashes") @Size(min = 1, max = 40) leaves: List<String>,
        @ForAll @IntRange(min = 0, max = 39) index: Int,
        @ForAll("hashes") @Size(value = 1) replacement: List<String>,
    ) {
        val i = index % leaves.size
        if (leaves[i] == replacement[0]) return
        val altered = leaves.toMutableList().also { it[i] = replacement[0] }
        assertNotEquals(Merkle.root(leaves), Merkle.root(altered))
    }

    @Property
    fun `swapping two different leaves changes the Merkle root`(
        @ForAll("hashes") @Size(min = 2, max = 40) leaves: List<String>,
        @ForAll @IntRange(min = 0, max = 39) a: Int,
        @ForAll @IntRange(min = 0, max = 39) b: Int,
    ) {
        val i = a % leaves.size
        val j = b % leaves.size
        if (leaves[i] == leaves[j]) return
        val swapped =
            leaves.toMutableList().also {
                it[i] = leaves[j]
                it[j] = leaves[i]
            }
        assertNotEquals(Merkle.root(leaves), Merkle.root(swapped))
    }

    @Provide
    fun hashes(): Arbitrary<List<String>> =
        Arbitraries
            .strings()
            .withChars("0123456789abcdef")
            .ofLength(64)
            .list()
}
