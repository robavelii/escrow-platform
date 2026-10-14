package et.escrow.ussdmanager.channel

import et.escrow.ussdmanager.api.RequestSigner
import et.escrow.ussdmanager.journal.IllegalJournalTransition
import et.escrow.ussdmanager.journal.Journal
import et.escrow.ussdmanager.journal.JournalCorruptException
import et.escrow.ussdmanager.journal.JournalState
import org.json.JSONArray
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class RequestSignerTest {
    private val key = TestDeviceKey()
    private val clock = Clock.fixed(Instant.parse("2026-10-13T12:00:00Z"), ZoneOffset.UTC)
    private val signer = RequestSigner("device-1", key, clock)

    @Test
    fun `the canonical text is exactly the documented one`() {
        val body = "{}".toByteArray()
        assertEquals(
            "ESCROW-DEVICE-V1\nGET\n/device/v1/commands/next\n1760356800000\nnonce\n" +
                "44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a",
            RequestSigner.canonical("get", "/device/v1/commands/next", "1760356800000", "nonce", body),
        )
        assertTrue(
            RequestSigner
                .canonical(
                    "POST",
                    "/p",
                    "1",
                    "n",
                    ByteArray(0),
                ).endsWith("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"),
        )
    }

    @Test
    fun `the canonical text matches every vector the backend is tested with`() {
        val vectors = JSONArray(File(System.getProperty("device.canonical") ?: error("device.canonical is not set")).readText())
        assertTrue(vectors.length() >= 4)
        for (i in 0 until vectors.length()) {
            val vector = vectors.getJSONObject(i)
            assertEquals(
                vector.getString("canonical"),
                RequestSigner.canonical(
                    vector.getString("method"),
                    vector.getString("path"),
                    vector.getString("timestamp"),
                    vector.getString("nonce"),
                    vector.getString("body").toByteArray(Charsets.UTF_8),
                ),
                vector.getString("name"),
            )
        }
    }

    @Test
    fun `headers carry a fresh nonce and a signature over the canonical text`() {
        val body = """{"state":"VERIFIED"}""".toByteArray()
        val first = signer.headers("POST", "/device/v1/commands/x/ack", body)
        val second = signer.headers("POST", "/device/v1/commands/x/ack", body)
        assertEquals("device-1", first["X-Device-Id"])
        assertEquals("1791892800000", first["X-Device-Timestamp"])
        assertNotEquals(first["X-Device-Nonce"], second["X-Device-Nonce"])
        val canonical =
            RequestSigner.canonical(
                "POST",
                "/device/v1/commands/x/ack",
                "1791892800000",
                first.getValue("X-Device-Nonce"),
                body,
            )
        assertTrue(verifies(key.keys.public, canonical.toByteArray(), RequestSigner.unb64(first.getValue("X-Device-Signature"))))
        val tampered = RequestSigner.canonical("POST", "/device/v1/commands/y/ack", "1791892800000", first.getValue("X-Device-Nonce"), body)
        assertFalse(verifies(key.keys.public, tampered.toByteArray(), RequestSigner.unb64(first.getValue("X-Device-Signature"))))
    }
}

class JournalTest {
    @get:Rule val folder = TemporaryFolder()

    private val cipher = testCipher()

    private fun journal(file: File = File(folder.root, "journal.bin")) = Journal(file, cipher)

    @Test
    fun `states are kept across restarts and only legal moves are allowed`() {
        val journal = journal()
        journal.append("c1", JournalState.RECEIVED, mapOf("type" to "PAYOUT"))
        journal.append("c1", JournalState.VERIFIED)
        assertFailsWith<IllegalJournalTransition> { journal.append("c1", JournalState.REPORTED) }
        assertFailsWith<IllegalJournalTransition> { journal.append("c1", JournalState.RECEIVED) }
        assertFailsWith<IllegalJournalTransition> { journal.append("c2", JournalState.STARTED) }
        journal.append("c1", JournalState.STARTED)

        val reopened = journal()
        assertTrue(reopened.seen("c1"))
        assertEquals(JournalState.STARTED, reopened.latest("c1")!!.state)
        assertEquals("PAYOUT", reopened.latest("c1")!!.data["type"], "data accumulates along the way")
        assertEquals(listOf("c1"), reopened.unfinished().map { it.commandId })
        reopened.append("c1", JournalState.REPORTED)
        assertTrue(journal().unfinished().isEmpty())
    }

    @Test
    fun `records are encrypted at rest`() {
        val file = File(folder.root, "journal.bin")
        Journal(file, cipher).append("b7c1-secret-command", JournalState.RECEIVED, mapOf("recipient" to "251900000000"))
        val raw = String(file.readBytes(), Charsets.ISO_8859_1)
        assertFalse("251900000000" in raw)
        assertFalse("b7c1-secret-command" in raw)
        assertFalse("RECEIVED" in raw)
    }

    @Test
    fun `a torn last record is dropped and the journal carries on`() {
        val file = File(folder.root, "journal.bin")
        val journal = Journal(file, cipher)
        journal.append("c1", JournalState.RECEIVED)
        journal.append("c1", JournalState.VERIFIED)
        val intact = file.length()
        journal.append("c1", JournalState.STARTED)
        for (which in 0..2) {
            val record = file.length() - intact
            val cut = listOf(1L, 5L, record - 1)[which]
            RandomAccessFile(file, "rw").use { it.setLength(intact + cut) }
            val reopened = Journal(file, cipher)
            assertEquals(JournalState.VERIFIED, reopened.latest("c1")!!.state, "cut $cut bytes into the STARTED record")
            assertEquals(intact, file.length(), "the torn tail is removed")
            reopened.append("c1", JournalState.STARTED)
        }
    }

    @Test
    fun `damage before the last record or a wrong key refuses to open and keeps the file`() {
        val file = File(folder.root, "journal.bin")
        val journal = Journal(file, cipher)
        journal.append("c1", JournalState.RECEIVED)
        journal.append("c2", JournalState.RECEIVED)
        val before = file.readBytes()

        assertFailsWith<JournalCorruptException> { Journal(file, testCipher()) }
        assertTrue(before.contentEquals(file.readBytes()), "nothing was cut")

        RandomAccessFile(file, "rw").use {
            it.seek(10)
            it.write(it.read() xor 0xFF)
        }
        val damaged = file.readBytes()
        assertFailsWith<JournalCorruptException> { Journal(file, cipher) }
        assertTrue(damaged.contentEquals(file.readBytes()))
    }
}
