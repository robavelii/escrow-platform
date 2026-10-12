package et.escrow.audit

import org.junit.jupiter.api.Test
import java.security.MessageDigest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

class MerkleTest {
    private fun sha(vararg parts: ByteArray) = MessageDigest.getInstance("SHA-256").digest(parts.fold(ByteArray(0)) { a, b -> a + b })

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    private val a = "a".repeat(64)
    private val b = "b".repeat(64)
    private val c = "c".repeat(64)

    private fun leaf(h: String) = sha(byteArrayOf(0), ByteArray(32) { h.substring(0, 2).toInt(16).toByte() })

    @Test
    fun `single leaf root is the hashed leaf`() {
        assertEquals(hex(leaf(a)), Merkle.root(listOf(a)))
    }

    @Test
    fun `two and three leaves follow the documented construction`() {
        assertEquals(hex(sha(byteArrayOf(1), leaf(a), leaf(b))), Merkle.root(listOf(a, b)))
        val left = sha(byteArrayOf(1), leaf(a), leaf(b))
        val right = sha(byteArrayOf(1), leaf(c), leaf(c))
        assertEquals(hex(sha(byteArrayOf(1), left, right)), Merkle.root(listOf(a, b, c)))
    }

    @Test
    fun `order and content both change the root`() {
        assertNotEquals(Merkle.root(listOf(a, b)), Merkle.root(listOf(b, a)))
        assertNotEquals(Merkle.root(listOf(a, b)), Merkle.root(listOf(a, c)))
    }

    @Test
    fun `rejects empty input and malformed hashes`() {
        assertFailsWith<IllegalArgumentException> { Merkle.root(emptyList()) }
        assertFailsWith<IllegalArgumentException> { Merkle.root(listOf("XYZ")) }
    }
}
