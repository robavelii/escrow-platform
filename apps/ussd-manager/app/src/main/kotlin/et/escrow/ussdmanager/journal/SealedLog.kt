package et.escrow.ussdmanager.journal

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.zip.CRC32

/**
 * An append-only file of encrypted records: `[length][sealed bytes][CRC-32]` each, forced to storage (fsync) before
 * [append] returns, so a record is either fully on disk or absent.
 *
 * [replay] reads every record back. A torn final record (power lost mid-write) is cut off. Damage anywhere else, or a
 * record that cannot be decrypted, throws [JournalCorruptException] and leaves the file untouched.
 */
class SealedLog(
    private val file: File,
    private val cipher: RecordCipher,
) {
    @Synchronized
    fun append(plain: ByteArray) {
        val sealed = cipher.seal(plain)
        val crc = CRC32().apply { update(sealed) }.value.toInt()
        val record =
            ByteBuffer
                .allocate(4 + sealed.size + 4)
                .putInt(sealed.size)
                .put(sealed)
                .putInt(crc)
                .array()
        RandomAccessFile(file, "rw").use { raf ->
            raf.seek(raf.length())
            raf.write(record)
            raf.fd.sync()
        }
    }

    @Synchronized
    fun replay(): List<ByteArray> {
        if (!file.exists()) return emptyList()
        val records = mutableListOf<ByteArray>()
        RandomAccessFile(file, "rw").use { raf ->
            var good = 0L
            val length = raf.length()
            while (good < length) {
                if (good + 4 > length) break // torn: not even a length
                raf.seek(good)
                val size = raf.readInt()
                val end = good + 8 + size
                if (size <= 0 || end > length) break // torn: the last record was cut short
                val sealed = ByteArray(size).also { raf.readFully(it) }
                val crc = raf.readInt()
                if (CRC32().apply { update(sealed) }.value.toInt() != crc) {
                    if (end == length) break // torn: the last record's bytes never all reached storage
                    throw JournalCorruptException("record at $good is damaged and is not the last one")
                }
                records +=
                    try {
                        cipher.open(sealed)
                    } catch (e: Exception) {
                        throw JournalCorruptException("record at $good cannot be decrypted (${e.javaClass.simpleName})")
                    }
                good = end
            }
            if (good < length) {
                raf.setLength(good)
                raf.fd.sync()
            }
        }
        return records
    }
}
