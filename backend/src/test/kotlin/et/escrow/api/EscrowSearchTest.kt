package et.escrow.api

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EscrowSearchTest {
    @Test
    fun `a reference is read however it was typed`() {
        for (typed in listOf("ESC-7K3Q-X9MZ", "esc-7k3q-x9mz", "ESC7K3QX9MZ", "7k3q x9mz", " 7K3Q-X9MZ ")) {
            assertEquals("ESC-7K3Q-X9MZ", EscrowSearch.of(typed).reference, typed)
        }
        assertEquals("ESC-1100-0ABC", EscrowSearch.reference("IlOO-0abc"), "I and L are 1, O is 0")
        assertNull(EscrowSearch.reference("ESC-7K3Q-X9M"), "too short")
        assertNull(EscrowSearch.reference("ESC-7K3Q-X9MU"), "U is not in the alphabet")
    }

    @Test
    fun `a Telebirr number is read in its usual forms`() {
        for (typed in listOf("0911223344", "0911 22 33 44", "911223344", "+251911223344", "251-911-223-344")) {
            assertEquals("telebirr:0911223344", EscrowSearch.of(typed).destination, typed)
        }
        assertEquals("telebirr:0711223344", EscrowSearch.of("+251711223344").destination)
        assertNull(EscrowSearch.of("0811223344").destination)
        assertNull(EscrowSearch.of("phone 0911223344").destination)
    }

    @Test
    fun `every other reading`() {
        val id = UUID.randomUUID()
        assertEquals(id, EscrowSearch.of(id.toString()).id)
        assertEquals("DJU3HECZ9L", EscrowSearch.of("dju3hecz9l").transactionId)
        assertEquals("%lap\\%top\\_\\\\%", EscrowSearch.of("lap%top_\\").words, "wildcards are escaped")
        assertNull(EscrowSearch.of("ab").words, "too short to search descriptions")
        assertTrue(EscrowSearch.of("  ").everything)
        assertTrue(EscrowSearch.of(null).everything)
    }
}
