package et.escrow.ussdmanager.integrity

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DerReaderTest {
    @Test
    fun `reads high tag numbers`() {
        val element = DerReader(DerBuilder.explicit(704, DerBuilder.integer(5))).readAll().single()
        assertTrue(element.isContextSpecific(704))
        assertEquals(5, element.children().single().asInt())
    }

    @Test
    fun `reads long-form lengths`() {
        val payload = ByteArray(300) { it.toByte() }
        val element = DerReader(DerBuilder.octets(payload)).readAll().single()
        assertContentEquals(payload, element.value)
    }

    @Test
    fun `decodes negative integers`() {
        assertEquals(-1, DerReader(DerBuilder.integer(-1)).readAll().single().asInt())
    }

    @Test
    fun `rejects truncated input`() {
        val full = DerBuilder.octets(ByteArray(10))
        assertFailsWith<DerException> { DerReader(full.copyOf(full.size - 1)).readAll() }
    }

    @Test
    fun `rejects indefinite lengths`() {
        assertFailsWith<DerException> { DerReader(byteArrayOf(0x30, 0x80.toByte(), 0, 0)).readAll() }
    }

    @Test
    fun `rejects oversized length fields`() {
        assertFailsWith<DerException> { DerReader(byteArrayOf(0x04, 0x84.toByte(), 0x7F, 0, 0, 0)).readAll() }
    }

    @Test
    fun `rejects empty input as a missing element`() {
        assertFailsWith<DerException> { DerReader(byteArrayOf(0x04)).readAll() }
    }
}
