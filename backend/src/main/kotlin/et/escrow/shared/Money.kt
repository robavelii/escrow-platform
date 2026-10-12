package et.escrow.shared

/**
 * An amount of Ethiopian birr held as an exact number of centimes (1 ETB = 100 centimes).
 *
 * The platform is ETB-only, so the currency is implied. All arithmetic is exact: overflow throws
 * instead of wrapping, and no floating-point type is ever used to create or combine amounts.
 */
@JvmInline
value class Money private constructor(
    val centimes: Long,
) : Comparable<Money> {
    operator fun plus(other: Money): Money = Money(Math.addExact(centimes, other.centimes))

    operator fun minus(other: Money): Money = Money(Math.subtractExact(centimes, other.centimes))

    operator fun unaryMinus(): Money = Money(Math.negateExact(centimes))

    override fun compareTo(other: Money): Int = centimes.compareTo(other.centimes)

    val isZero: Boolean get() = centimes == 0L
    val isPositive: Boolean get() = centimes > 0L
    val isNegative: Boolean get() = centimes < 0L

    /**
     * Returns [basisPoints] / 10,000 of this amount, rounded down to the centime.
     *
     * Rounding down means a fee never exceeds the advertised rate. Only defined for non-negative amounts.
     */
    fun basisPoints(basisPoints: Int): Money {
        require(basisPoints in 0..MAX_BASIS_POINTS) { "basis points must be in 0..$MAX_BASIS_POINTS, was $basisPoints" }
        require(!isNegative) { "basis points of a negative amount are not defined" }
        return Money(Math.multiplyExact(centimes, basisPoints.toLong()) / MAX_BASIS_POINTS)
    }

    /** Plain decimal birr, e.g. `5000.37`, `-0.05`. */
    fun toPlainString(): String {
        val sign = if (centimes < 0) "-" else ""
        val abs = Math.absExact(centimes)
        return "$sign${abs / CENTIMES_PER_BIRR}.${(abs % CENTIMES_PER_BIRR).toString().padStart(2, '0')}"
    }

    override fun toString(): String = "${toPlainString()} ETB"

    companion object {
        const val CENTIMES_PER_BIRR = 100L
        private const val MAX_BASIS_POINTS = 10_000

        val ZERO = Money(0)

        fun ofCentimes(centimes: Long): Money = Money(centimes)

        fun ofBirr(birr: Long): Money = Money(Math.multiplyExact(birr, CENTIMES_PER_BIRR))

        private val DECIMAL = Regex("""^(-?)(\d{1,16})(?:\.(\d{1,2}))?$""")

        /**
         * Parses a decimal birr amount such as `"5000"`, `"5000.3"` or `"5000.37"`.
         *
         * Rejects more than two decimal places, separators, exponents and whitespace so that
         * an amount can never be silently rounded on the way in.
         */
        fun parse(text: String): Money {
            val match = DECIMAL.matchEntire(text) ?: throw IllegalArgumentException("invalid ETB amount: '$text'")
            val (sign, whole, fraction) = match.destructured
            val centimes = Math.addExact(Math.multiplyExact(whole.toLong(), CENTIMES_PER_BIRR), fraction.padEnd(2, '0').toLong())
            return Money(if (sign == "-") -centimes else centimes)
        }
    }
}

fun Iterable<Money>.sum(): Money = fold(Money.ZERO, Money::plus)
