package et.escrow.ussdmanager.journal

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.time.Clock
import java.time.Instant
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
 * Stored in a [SealedLog]: each state is fully on disk before [append] returns, a torn final record is cut off on
 * opening, and any other damage refuses to open: the app then refuses to run rather than forget what it has done.
 */
class Journal(
    file: File,
    cipher: RecordCipher,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val log = SealedLog(file, cipher)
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
        log.append(encode(entry))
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
        for (record in log.replay()) {
            val entry =
                try {
                    decode(record)
                } catch (e: Exception) {
                    throw JournalCorruptException("a journal record cannot be read (${e.javaClass.simpleName})")
                }
            latest[entry.commandId] = entry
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
