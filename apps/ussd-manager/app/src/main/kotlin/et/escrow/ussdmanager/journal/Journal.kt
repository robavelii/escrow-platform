package et.escrow.ussdmanager.journal

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.KeyStore
import java.time.Clock
import java.time.Instant
import java.util.zip.CRC32
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** A command's progress on this phone (DEVICE_API.md, "The journal and crash recovery"). */
enum class JournalState {
    RECEIVED,
    VERIFIED,
    REJECTED,
    STARTED,
    USSD_DONE,
    CONFIRMED,
    REPORTED,
    ;

    companion object {
        /** The only moves a command can make. Anything else is a bug and is refused. */
        val NEXT: Map<JournalState?, Set<JournalState>> =
            mapOf(
                null to setOf(RECEIVED),
                RECEIVED to setOf(VERIFIED, REJECTED),
                VERIFIED to setOf(STARTED, REJECTED),
                REJECTED to setOf(REPORTED),
                STARTED to setOf(USSD_DONE, CONFIRMED, REPORTED),
                USSD_DONE to setOf(CONFIRMED, REPORTED),
                CONFIRMED to setOf(REPORTED),
                REPORTED to emptySet(),
            )
    }
}

data class JournalEntry(
    val commandId: String,
    val state: JournalState,
    val at: Instant,
    /** Anything the state needs later: the command, a result, a reason. Encrypted at rest with the record. */
    val data: Map<String, String> = emptyMap(),
) {
    override fun toString() = "JournalEntry($commandId, $state)"
}

/** Seals journal records so a copied file reveals nothing and cannot be edited unnoticed. */
interface RecordCipher {
    fun seal(plain: ByteArray): ByteArray

    fun open(sealed: ByteArray): ByteArray
}

class JournalCorruptException(
    message: String,
) : IllegalStateException(message)

class IllegalJournalTransition(
    commandId: String,
    from: JournalState?,
    to: JournalState,
) : IllegalStateException("command $commandId cannot go from $from to $to")

/**
 * An append-only journal of every command this phone handles, kept so that it never executes a command twice, even
 * across crashes and reboots.
 *
 * Each record is `[length][sealed bytes][CRC-32]`, appended and forced to storage (fsync) before [append] returns: a
 * state is either fully on disk or absent. On opening, the file is replayed and a torn final record (power lost
 * mid-write) is cut off. Damage anywhere else, or a record that cannot be decrypted, throws [JournalCorruptException]
 * and leaves the file untouched: the app then refuses to run rather than forget what it has done.
 */
class Journal(
    private val file: File,
    private val cipher: RecordCipher,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val latest = LinkedHashMap<String, JournalEntry>()

    init {
        replay()
    }

    @Synchronized
    fun append(
        commandId: String,
        state: JournalState,
        data: Map<String, String> = emptyMap(),
    ): JournalEntry {
        val from = latest[commandId]?.state
        if (state !in JournalState.NEXT.getValue(from)) throw IllegalJournalTransition(commandId, from, state)
        val entry = JournalEntry(commandId, state, clock.instant(), (latest[commandId]?.data ?: emptyMap()) + data)
        val sealed = cipher.seal(encode(entry))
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
        latest[commandId] = entry
        return entry
    }

    @Synchronized
    fun seen(commandId: String): Boolean = commandId in latest

    @Synchronized
    fun latest(commandId: String): JournalEntry? = latest[commandId]

    /** Commands not yet REPORTED, oldest first: what recovery must finish. */
    @Synchronized
    fun unfinished(): List<JournalEntry> = latest.values.filter { it.state != JournalState.REPORTED }

    private fun replay() {
        if (!file.exists()) return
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
                val entry =
                    try {
                        decode(cipher.open(sealed))
                    } catch (e: Exception) {
                        throw JournalCorruptException("record at $good cannot be decrypted (${e.javaClass.simpleName})")
                    }
                latest[entry.commandId] = entry
                good = end
            }
            if (good < length) {
                raf.setLength(good)
                raf.fd.sync()
            }
        }
    }

    private fun encode(entry: JournalEntry): ByteArray =
        JSONObject()
            .put("id", entry.commandId)
            .put("state", entry.state.name)
            .put("at", entry.at.toString())
            .put("data", JSONObject(entry.data))
            .toString()
            .toByteArray(Charsets.UTF_8)

    private fun decode(bytes: ByteArray): JournalEntry {
        val json = JSONObject(String(bytes, Charsets.UTF_8))
        val data = json.getJSONObject("data")
        return JournalEntry(
            json.getString("id"),
            JournalState.valueOf(json.getString("state")),
            Instant.parse(json.getString("at")),
            data.keys().asSequence().associateWith { data.getString(it) },
        )
    }
}

/** AES-256-GCM with a random 12-byte IV per record, prefixed to the ciphertext. */
open class AesGcmCipher(
    private val key: () -> SecretKey,
) : RecordCipher {
    override fun seal(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key()) }
        return cipher.iv + cipher.doFinal(plain)
    }

    override fun open(sealed: ByteArray): ByteArray {
        require(sealed.size > IV_BYTES) { "record too short" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, sealed, 0, IV_BYTES))
        return cipher.doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES)
    }

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}

/** The journal key lives in Android Keystore and never leaves it. */
object KeystoreJournalCipher : AesGcmCipher(::journalKey)

private const val JOURNAL_KEY_ALIAS = "journal-key"

private fun journalKey(): SecretKey {
    val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    (keyStore.getKey(JOURNAL_KEY_ALIAS, null) as? SecretKey)?.let { return it }
    val spec =
        KeyGenParameterSpec
            .Builder(JOURNAL_KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
    return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply { init(spec) }.generateKey()
}
