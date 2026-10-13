package et.escrow.ussdmanager.sms

import et.escrow.ussdmanager.api.RequestSigner
import et.escrow.ussdmanager.channel.FakeBackend
import et.escrow.ussdmanager.channel.TestDeviceKey
import et.escrow.ussdmanager.channel.TlsServer
import et.escrow.ussdmanager.channel.testCipher
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SmsIngestTest {
    @get:Rule val folder = TemporaryFolder()

    private val cipher = testCipher()
    private val outboxFile by lazy { File(folder.root, "sms-outbox.bin") }
    private val tls = TlsServer()
    private val deviceKey = TestDeviceKey()
    private val backend = FakeBackend("device-1", deviceKey.keys.public).also { tls.server.dispatcher = it }

    @After
    fun stop() = tls.close()

    private fun outbox() = SmsOutbox(outboxFile, cipher)

    private val credit =
        "Dear Tewodros \nYou have received ETB 2,206.02 from Bereket Girma(2519****9571)  on 12/10/2026 17:19:25. " +
            "Your transaction number is DJP9VYVB3U. Your current E-Money Account balance is ETB 4,624.92.\nThank you for using telebirr\nEthio telecom"
    private val balance =
        "Dear \nYour telebirr Customer Incentive Account Balance is : ETB 5.40\nCustomer E-Money Account Balance is : ETB 437.03\n" +
            "Thank you for using telebirr\nEthio telecom"
    private val receivedAt = Instant.parse("2026-10-12T14:20:46Z")

    @Test
    fun `a transaction is stored once however often it is delivered or re-scanned`() {
        val ingest = SmsIngest(outbox())
        val stored = assertIs<IngestResult.Stored>(ingest.accept("127", credit, receivedAt, SmsSource.BROADCAST))
        assertEquals("DJP9VYVB3U", stored.event.dedupeKey)
        assertFalse(stored.event.timeSuspect)
        assertEquals(IngestResult.Duplicate, ingest.accept("127", credit, receivedAt, SmsSource.BROADCAST))
        assertEquals(
            IngestResult.Duplicate,
            SmsIngest(outbox()).accept("127", credit, receivedAt.plusSeconds(60), SmsSource.RESCAN),
            "survives a restart",
        )
        assertEquals(1, outbox().pending().size)
    }

    @Test
    fun `other senders and non-transaction messages are ignored`() {
        val ingest = SmsIngest(outbox())
        assertEquals(IngestResult.Ignored, ingest.accept("telebirr", credit, receivedAt, SmsSource.BROADCAST))
        assertEquals(
            IngestResult.Ignored,
            ingest.accept("127", "Sorry, your PIN or password is incorrect. please check and try again.", receivedAt, SmsSource.BROADCAST),
        )
        assertTrue(outbox().pending().isEmpty())
    }

    @Test
    fun `a message without a transaction id is keyed by its body`() {
        val ingest = SmsIngest(outbox())
        val stored = assertIs<IngestResult.Stored>(ingest.accept("127", balance, receivedAt, SmsSource.RESCAN))
        assertTrue(stored.event.dedupeKey.startsWith("sha256:"))
        assertEquals(IngestResult.Duplicate, ingest.accept("127", balance, receivedAt, SmsSource.RESCAN))
    }

    @Test
    fun `a body time far from the arrival time is flagged`() {
        val savings =
            "Dear Dawit\nYou have successfully deposited ETB 2.80 from your telebirr account to your Sinq saving account " +
                "on  2611-05-28 16:10:00 with transaction number BGM2YR2Q5W. Your current saving balance is ETB 7.00.\n" +
                "Thank you for using telebirr \nEthio telecom in partnership with CBE"
        val event =
            assertIs<IngestResult.Stored>(
                SmsIngest(outbox()).accept("127", savings, Instant.parse("2024-07-16T17:09:00Z"), SmsSource.BROADCAST),
            ).event
        assertTrue(event.timeSuspect, "the year 2611 is not when the phone received it")
        val late = credit.replace("DJP9VYVB3U", "DJP9VYVB3V")
        assertTrue(
            assertIs<IngestResult.Stored>(
                SmsIngest(outbox()).accept("127", late, receivedAt.plusSeconds(7200), SmsSource.RESCAN),
            ).event.timeSuspect,
        )
    }

    @Test
    fun `the outbox is encrypted at rest`() {
        SmsIngest(outbox()).accept("127", credit, receivedAt, SmsSource.BROADCAST)
        val raw = String(outboxFile.readBytes(), Charsets.ISO_8859_1)
        assertFalse("DJP9VYVB3U" in raw || "Bereket" in raw || "4,624.92" in raw)
    }

    @Test
    fun `pending events are uploaded signed, retried after a failure, and never sent twice`() {
        val outbox = outbox()
        val ingest = SmsIngest(outbox)
        ingest.accept("127", credit, receivedAt, SmsSource.BROADCAST)
        ingest.accept("127", balance, receivedAt, SmsSource.RESCAN)
        val uploader = SmsUploader(outbox, tls.api(), RequestSigner("device-1", deviceKey))

        backend.failNextSms = 1
        assertEquals(0, uploader.upload())
        assertEquals(2, outbox.pending().size)

        assertEquals(2, uploader.upload())
        assertTrue(backend.badSignatures.isEmpty())
        val first = backend.smsEvents.first()
        assertEquals("DJP9VYVB3U", first.getString("dedupeKey"))
        assertEquals("2206.02", first.getJSONObject("parsed").getString("amount"))
        assertEquals("CREDIT", first.getJSONObject("parsed").getString("kind"))

        val reopened = outbox()
        assertTrue(reopened.pending().isEmpty(), "sent events stay sent after a restart")
        assertEquals(IngestResult.Duplicate, SmsIngest(reopened).accept("127", credit, receivedAt, SmsSource.RESCAN))
        assertEquals(0, SmsUploader(reopened, tls.api(), RequestSigner("device-1", deviceKey)).upload())
        assertEquals(2, backend.smsEvents.size)
    }
}
