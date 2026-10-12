package et.escrow.shared

import java.security.SecureRandom
import java.time.Clock
import java.util.UUID

/**
 * Generates RFC 9562 version 7 UUIDs: a 48-bit Unix-millisecond timestamp followed by random bits.
 *
 * They sort by creation time, which keeps B-tree indexes compact, and they are not enumerable.
 */
class Ids(
    private val clock: Clock = Clock.systemUTC(),
    private val random: SecureRandom = SecureRandom(),
) {
    fun next(): UUID {
        val millis = clock.millis()
        require(millis in 0..MAX_TIMESTAMP) { "timestamp out of UUIDv7 range: $millis" }
        val randA = random.nextInt(1 shl 12).toLong()
        val randB = random.nextLong() and RAND_B_MASK
        val msb = (millis shl 16) or VERSION_7 or randA
        val lsb = VARIANT_RFC_9562 or randB
        return UUID(msb, lsb)
    }

    companion object {
        private const val MAX_TIMESTAMP = (1L shl 48) - 1
        private const val VERSION_7 = 0x7000L
        private const val RAND_B_MASK = (1L shl 62) - 1
        private const val VARIANT_RFC_9562 = Long.MIN_VALUE // binary 10 in the two most significant bits

        private val default = Ids()

        fun newId(): UUID = default.next()
    }
}
