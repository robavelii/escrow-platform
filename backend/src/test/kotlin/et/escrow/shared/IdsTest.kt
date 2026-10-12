package et.escrow.shared

import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class IdsTest {
    @Test
    fun `generates RFC 9562 version 7 ids`() {
        val id = Ids.newId()
        assertEquals(7, id.version())
        assertEquals(2, id.variant())
    }

    @Test
    fun `embeds the creation millisecond in the leading 48 bits`() {
        val instant = Instant.parse("2026-10-12T09:30:00.123Z")
        val id = Ids(Clock.fixed(instant, ZoneOffset.UTC)).next()
        assertEquals(instant.toEpochMilli(), id.mostSignificantBits ushr 16)
    }

    @Test
    fun `ids from later milliseconds sort after earlier ones`() {
        val earlier = Ids(Clock.fixed(Instant.ofEpochMilli(1_000), ZoneOffset.UTC)).next()
        val later = Ids(Clock.fixed(Instant.ofEpochMilli(1_001), ZoneOffset.UTC)).next()
        assertTrue(earlier.toString() < later.toString())
    }

    @Test
    fun `does not repeat`() {
        val ids = (1..10_000).map { Ids.newId() }.toSet()
        assertEquals(10_000, ids.size)
    }
}
