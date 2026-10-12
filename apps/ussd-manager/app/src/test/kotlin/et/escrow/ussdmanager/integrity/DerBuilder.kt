package et.escrow.ussdmanager.integrity

import java.io.ByteArrayOutputStream

/** Test-only DER encoder used to build attestation extensions with known contents. */
object DerBuilder {
    fun tlv(
        tagClass: Int,
        constructed: Boolean,
        tagNumber: Long,
        content: ByteArray,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        val head = (tagClass shl 6) or (if (constructed) 0x20 else 0)
        if (tagNumber < 31) {
            out.write(head or tagNumber.toInt())
        } else {
            out.write(head or 0x1F)
            val groups = mutableListOf<Int>()
            var n = tagNumber
            do {
                groups.add(0, (n and 0x7F).toInt())
                n = n ushr 7
            } while (n > 0)
            groups.forEachIndexed { i, g -> out.write(if (i < groups.size - 1) g or 0x80 else g) }
        }
        val len = content.size
        when {
            len < 0x80 -> out.write(len)
            len <= 0xFF -> {
                out.write(0x81)
                out.write(len)
            }
            else -> {
                out.write(0x82)
                out.write(len ushr 8)
                out.write(len and 0xFF)
            }
        }
        out.write(content)
        return out.toByteArray()
    }

    fun sequence(vararg children: ByteArray) = tlv(0, true, 16, concat(*children))

    fun integer(value: Int) = tlv(0, false, 2, byteArrayOf(value.toByte()))

    fun enumerated(value: Int) = tlv(0, false, 10, byteArrayOf(value.toByte()))

    fun boolean(value: Boolean) = tlv(0, false, 1, byteArrayOf(if (value) 0xFF.toByte() else 0))

    fun octets(value: ByteArray) = tlv(0, false, 4, value)

    fun explicit(
        tagNumber: Long,
        inner: ByteArray,
    ) = tlv(2, true, tagNumber, inner)

    fun concat(vararg parts: ByteArray): ByteArray = parts.fold(ByteArray(0)) { acc, b -> acc + b }

    fun rootOfTrust(
        locked: Boolean,
        bootState: Int,
    ) = explicit(
        704,
        sequence(octets(ByteArray(32) { 7 }), boolean(locked), enumerated(bootState), octets(ByteArray(32) { 9 })),
    )

    /** A KeyDescription wrapped in the OCTET STRING that `getExtensionValue` returns. */
    fun extension(
        securityLevel: Int = 1,
        challenge: ByteArray,
        hardwareRootOfTrust: ByteArray? = rootOfTrust(locked = true, bootState = 0),
        softwareAuthorizations: ByteArray = ByteArray(0),
        extraHardwareAuthorizations: ByteArray = explicit(705, integer(14)),
    ): ByteArray {
        val keyDescription =
            sequence(
                integer(200),
                enumerated(securityLevel),
                integer(200),
                enumerated(securityLevel),
                octets(challenge),
                octets(ByteArray(0)),
                sequence(softwareAuthorizations),
                sequence(concat(extraHardwareAuthorizations, hardwareRootOfTrust ?: ByteArray(0))),
            )
        return octets(keyDescription)
    }
}
