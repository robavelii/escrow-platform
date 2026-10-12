package et.escrow.escrow

import et.escrow.shared.Money
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class SettlementTest {
    @Test
    fun `seller-paid fee is deducted from the seller`() {
        assertEquals(
            Settlement(deposit = Money.parse("5000"), sellerNet = Money.parse("4950"), fee = Money.parse("50")),
            Settlement.of(Money.parse("5000"), 100, FeePayer.SELLER),
        )
    }

    @Test
    fun `buyer-paid fee is added to the deposit`() {
        assertEquals(
            Settlement(deposit = Money.parse("5050"), sellerNet = Money.parse("5000"), fee = Money.parse("50")),
            Settlement.of(Money.parse("5000"), 100, FeePayer.BUYER),
        )
    }

    @Test
    fun `deposit always equals seller net plus fee`() {
        for (centimes in 1L..5_000L step 7) {
            for (payer in FeePayer.entries) {
                val s = Settlement.of(Money.ofCentimes(centimes), 137, payer)
                assertEquals(s.deposit, s.sellerNet + s.fee)
            }
        }
    }
}
