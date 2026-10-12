package et.escrow.audit

import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

data class AuditEvent(
    val id: UUID,
    val entityType: String,
    val entityId: String,
    val seq: Long,
    val actor: String,
    val action: String,
    val beforeState: String?,
    val afterState: String?,
    val correlationId: String?,
    val occurredAt: Instant,
    val hash: String,
)

/** Result of re-deriving one entity's chain from its stored events. */
data class ChainVerification(
    val entityType: String,
    val entityId: String,
    val events: Int,
    val problems: List<String>,
) {
    val intact: Boolean get() = problems.isEmpty()
}

data class AuditAnchor(
    val id: UUID,
    val fromSeq: Long,
    val throughSeq: Long,
    val leafCount: Int,
    val merkleRoot: String,
    val createdAt: Instant,
)

/** Receives each new anchor so it can be stored somewhere the database's operators cannot rewrite. */
fun interface AnchorSink {
    fun publish(anchor: AuditAnchor)
}

/**
 * Binary Merkle tree over event hashes, with domain separation between leaves (0x00) and inner nodes (0x01)
 * so a leaf can never be passed off as an inner node. An odd node at any level is paired with itself.
 */
object Merkle {
    fun root(leafHashesHex: List<String>): String {
        require(leafHashesHex.isNotEmpty()) { "a Merkle root needs at least one leaf" }
        var level = leafHashesHex.map { sha256(byteArrayOf(0x00) + hexToBytes(it)) }
        while (level.size > 1) {
            level = level.chunked(2).map { pair -> sha256(byteArrayOf(0x01) + pair[0] + (pair.getOrNull(1) ?: pair[0])) }
        }
        return level.single().joinToString("") { "%02x".format(it) }
    }

    private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun hexToBytes(hex: String): ByteArray {
        require(hex.length % 2 == 0 && hex.all { it in "0123456789abcdef" }) { "not a lowercase hex hash: '$hex'" }
        return ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}
