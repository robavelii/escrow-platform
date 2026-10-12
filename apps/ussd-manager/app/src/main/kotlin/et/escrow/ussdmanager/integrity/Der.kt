package et.escrow.ussdmanager.integrity

/** One DER tag-length-value element. [value] is a copy of the content octets. */
class DerElement(
    val tagClass: Int,
    val constructed: Boolean,
    val tagNumber: Long,
    val value: ByteArray,
) {
    fun children(): List<DerElement> {
        check(constructed) { "primitive element has no children" }
        return DerReader(value).readAll()
    }

    fun isUniversal(tagNumber: Long) = tagClass == CLASS_UNIVERSAL && this.tagNumber == tagNumber

    fun isContextSpecific(tagNumber: Long) = tagClass == CLASS_CONTEXT_SPECIFIC && this.tagNumber == tagNumber

    companion object {
        const val CLASS_UNIVERSAL = 0
        const val CLASS_CONTEXT_SPECIFIC = 2

        const val TAG_BOOLEAN = 1L
        const val TAG_INTEGER = 2L
        const val TAG_OCTET_STRING = 4L
        const val TAG_ENUMERATED = 10L
        const val TAG_SEQUENCE = 16L
    }
}

/**
 * Minimal strict DER reader: definite lengths only, high tag numbers supported, every length bounds-checked.
 * Anything malformed throws [DerException]; callers treat that as an integrity failure.
 */
class DerReader(
    private val bytes: ByteArray,
) {
    private var pos = 0

    fun readAll(): List<DerElement> {
        val out = mutableListOf<DerElement>()
        while (pos < bytes.size) out += read()
        return out
    }

    private fun read(): DerElement {
        val first = nextByte()
        val tagClass = first ushr 6
        val constructed = (first and 0x20) != 0
        var tagNumber = (first and 0x1F).toLong()
        if (tagNumber == 0x1FL) {
            tagNumber = 0
            var octets = 0
            do {
                val b = nextByte()
                if (++octets > 4) throw DerException("tag number too large")
                tagNumber = (tagNumber shl 7) or (b and 0x7F).toLong()
            } while (b and 0x80 != 0)
        }
        val length = readLength()
        if (length > bytes.size - pos) throw DerException("length $length exceeds remaining ${bytes.size - pos} bytes")
        val value = bytes.copyOfRange(pos, pos + length)
        pos += length
        return DerElement(tagClass, constructed, tagNumber, value)
    }

    private fun readLength(): Int {
        val first = nextByte()
        if (first and 0x80 == 0) return first
        val octets = first and 0x7F
        if (octets == 0) throw DerException("indefinite length is not DER")
        if (octets > 3) throw DerException("length field too long")
        var length = 0
        repeat(octets) { length = (length shl 8) or nextByte() }
        return length
    }

    private fun nextByte(): Int {
        if (pos >= bytes.size) throw DerException("unexpected end of data")
        return bytes[pos++].toInt() and 0xFF
    }
}

class DerException(
    message: String,
) : Exception(message)

internal fun DerElement.asInt(): Int {
    if (constructed || value.isEmpty() || value.size > 4) throw DerException("invalid INTEGER/ENUMERATED")
    var result = if (value[0] < 0) -1 else 0
    for (b in value) result = (result shl 8) or (b.toInt() and 0xFF)
    return result
}

internal fun DerElement.asBoolean(): Boolean {
    if (!isUniversal(DerElement.TAG_BOOLEAN) || value.size != 1) throw DerException("invalid BOOLEAN")
    return value[0] != 0.toByte()
}
