package et.escrow.shared

import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class MoneyTest {
    @ParameterizedTest
    @CsvSource(
        "0, 0",
        "5000, 500000",
        "5000.3, 500030",
        "5000.37, 500037",
        "0.05, 5",
        "-12.50, -1250",
    )
    fun `parses decimal birr exactly`(
        text: String,
        centimes: Long,
    ) {
        assertEquals(centimes, Money.parse(text).centimes)
    }

    @ParameterizedTest
    @ValueSource(strings = ["", " 5", "5 ", "5.123", "1e3", "5,000", ".5", "5.", "+5", "abc", "99999999999999999"])
    fun `rejects ambiguous or lossy input`(text: String) {
        assertFailsWith<IllegalArgumentException> { Money.parse(text) }
    }

    @Test
    fun `formats back to plain birr`() {
        assertEquals("5000.37", Money.ofCentimes(500037).toPlainString())
        assertEquals("0.05", Money.ofCentimes(5).toPlainString())
        assertEquals("-0.05", Money.ofCentimes(-5).toPlainString())
        assertEquals("5000.37 ETB", Money.parse("5000.37").toString())
    }

    @Test
    fun `arithmetic is exact and overflow throws`() {
        assertEquals(Money.ofCentimes(3), Money.ofCentimes(1) + Money.ofCentimes(2))
        assertEquals(Money.ofCentimes(-1), Money.ofCentimes(1) - Money.ofCentimes(2))
        assertFailsWith<ArithmeticException> { Money.ofCentimes(Long.MAX_VALUE) + Money.ofCentimes(1) }
        assertFailsWith<ArithmeticException> { Money.ofBirr(Long.MAX_VALUE) }
    }

    @Test
    fun `basis points round down so a fee never exceeds the rate`() {
        assertEquals(Money.parse("50.00"), Money.parse("5000.00").basisPoints(100))
        assertEquals(Money.ofCentimes(1), Money.ofCentimes(199).basisPoints(100))
        assertEquals(Money.ZERO, Money.ofCentimes(99).basisPoints(100))
        assertFailsWith<IllegalArgumentException> { Money.ofCentimes(-100).basisPoints(100) }
        assertFailsWith<IllegalArgumentException> { Money.ofCentimes(100).basisPoints(10_001) }
    }

    @Test
    fun `fee plus net always equals gross`() {
        for (centimes in 0L..20_000L) {
            val gross = Money.ofCentimes(centimes)
            val fee = gross.basisPoints(137)
            assertEquals(gross, fee + (gross - fee))
            assertTrue(!fee.isNegative && fee <= gross)
        }
    }

    @Test
    fun `sums an iterable`() {
        assertEquals(Money.parse("6.00"), listOf(Money.parse("1"), Money.parse("2"), Money.parse("3")).sum())
        assertEquals(Money.ZERO, emptyList<Money>().sum())
    }
}
