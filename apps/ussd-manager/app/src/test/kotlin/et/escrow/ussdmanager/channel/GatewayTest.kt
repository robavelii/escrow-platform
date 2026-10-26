package et.escrow.ussdmanager.channel

import et.escrow.ussdmanager.api.RequestSigner
import et.escrow.ussdmanager.command.CommandProcessor
import et.escrow.ussdmanager.command.CommandVerifier
import et.escrow.ussdmanager.command.Step
import et.escrow.ussdmanager.command.TicketManager
import et.escrow.ussdmanager.device.DeviceState
import et.escrow.ussdmanager.device.Enroller
import et.escrow.ussdmanager.device.EnrolmentOutcome
import et.escrow.ussdmanager.gateway.GatewayLoop
import et.escrow.ussdmanager.journal.Journal
import et.escrow.ussdmanager.sms.SmsEvent
import et.escrow.ussdmanager.sms.SmsKind
import et.escrow.ussdmanager.sms.SmsOutbox
import et.escrow.ussdmanager.sms.SmsSource
import et.escrow.ussdmanager.sms.SmsUploader
import et.escrow.ussdmanager.sms.TelebirrSms
import et.escrow.ussdmanager.ussd.BalanceChecker
import et.escrow.ussdmanager.ussd.MenuScriptStore
import org.json.JSONObject
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The phone's runtime against a fake backend over pinned TLS: enrolment, then the gateway loop (DEVICE_API.md). */
class GatewayTest {
    @get:Rule val folder = TemporaryFolder()

    private val tls = TlsServer()
    private val deviceKey = TestDeviceKey()
    private val attestor = TestAttestor(deviceKey)
    private val backend = FakeBackend("device-1", deviceKey.keys.public).also { tls.server.dispatcher = it }
    private val signer = RequestSigner("device-1", deviceKey)
    private val commandKey = CommandSigner()
    private val clock = MovingClock(Instant.parse("2026-10-26T09:00:00Z"))
    private val cipher = testCipher()

    @After
    fun stop() = tls.close()

    @Test
    fun `a phone enrols with the console's one-time code, and a wrong code says so`() {
        val state = DeviceState(File(folder.root, "enrolment.json"))
        val enroller = Enroller(tls.api(), attestor, state, clock)

        assertEquals(EnrolmentOutcome.Refused("An enrolment code has 12 letters and digits."), enroller.enrol("7K3Q-X9", "Phone"))
        assertTrue(backend.enrolments.isEmpty())

        val wrong = enroller.enrol("AAAA-BBBB-CCCC", "Phone")
        assertEquals(EnrolmentOutcome.Refused("The code is wrong, used or expired. Issue a new one in the console."), wrong)
        assertNull(state.current())

        backend.attestationOutcome = 403
        val unlocked = enroller.enrol("7K3Q-X9MZ-P2DW", "Phone") as EnrolmentOutcome.Refused
        assertTrue(unlocked.message.contains("BOOTLOADER_UNLOCKED"), unlocked.message)
        backend.attestationOutcome = 200

        val enrolled = enroller.enrol("7k3q-x9mz-p2dw", "  Payout phone ") as EnrolmentOutcome.Enrolled
        assertEquals("device-1", enrolled.deviceId)
        assertEquals("7K3QX9MZP2DW", backend.enrolments.last().getString("enrolmentCode"), "typed any way, sent without dashes")
        assertEquals("Payout phone", backend.enrolments.last().getString("label"))
        assertEquals(DeviceState.Enrolled("device-1", "Payout phone", clock.instant()), state.current())
    }

    @Test
    fun `a failed integrity check is reported once and nothing runs after it`() {
        var integrity: String? = null
        val loop = loop(integrity = { integrity })
        assertTrue(loop.tick() is GatewayLoop.Tick.Ran)
        integrity = "key-attestation: bootloader unlocked"
        clock.advance(Duration.ofMinutes(15))

        assertEquals(GatewayLoop.Tick.Stopped("key-attestation: bootloader unlocked"), loop.tick())
        assertEquals(listOf("key-attestation: bootloader unlocked"), backend.integrityFailures)
        val calls = tls.server.requestCount
        clock.advance(Duration.ofMinutes(15))
        assertEquals(GatewayLoop.Tick.Stopped("key-attestation: bootloader unlocked"), loop.tick())
        assertEquals(calls, tls.server.requestCount, "a stopped loop calls nothing")
    }

    @Test
    fun `a credit SMS is posted, then a balance check, so the deposit has an after`() {
        val balances = CountingBalances("4624.92")
        val outbox = SmsOutbox(File(folder.root, "outbox.bin"), cipher)
        val loop = loop(balances = balances, outbox = outbox)
        loop.tick()
        assertEquals(1, balances.calls, "the first tick checks the balance: the deposit's before")
        assertEquals("USSD", backend.balances.single().getString("source"))
        assertEquals("4624.92", backend.balances.single().getString("balance"))

        clock.advance(Duration.ofMinutes(1))
        loop.tick()
        assertEquals(1, balances.calls, "no SMS and not due: no check")

        outbox.add(sms(SmsKind.CREDIT, "DET1AB2C3D"))
        clock.advance(Duration.ofMinutes(1))
        val tick = loop.tick() as GatewayLoop.Tick.Ran
        assertEquals(1, tick.smsSent)
        assertEquals(2, balances.calls)
        assertEquals(listOf("SMS", "BALANCE"), backend.order.takeLast(2), "the check lands after the SMS")

        outbox.add(sms(SmsKind.DEBIT, "DET9ZZ8YY7"))
        clock.advance(Duration.ofMinutes(1))
        loop.tick()
        assertEquals(2, balances.calls, "a debit is no deposit")

        clock.advance(Duration.ofMinutes(15))
        loop.tick()
        assertEquals(3, balances.calls, "idle: at least every 15 minutes")
    }

    @Test
    fun `no balance check can run until the closing screen is recorded, and nothing is posted`() {
        val loop = loop(balances = BalanceChecker { null })
        loop.tick()
        assertTrue(backend.balances.isEmpty())
    }

    @Test
    fun `the menu script is fetched and installed only when signed by the command key`() {
        val store = MenuScriptStore(File(folder.root, "menu-script.json"), commandKey.keys.public)
        backend.menuScript = envelope(script(version = 1), CommandSigner())
        val loop = loop(scripts = store)
        loop.tick()
        assertNull(store.current(), "signed by another key: not installed")

        backend.menuScript = envelope(script(version = 1), commandKey)
        clock.advance(Duration.ofHours(1))
        loop.tick()
        assertEquals(1, assertNotNull(store.current()).version)

        backend.menuScript = envelope(script(version = 2), commandKey)
        clock.advance(Duration.ofMinutes(5))
        loop.tick()
        assertEquals(1, store.current()!!.version, "fetched again only hourly once one is installed")
        clock.advance(Duration.ofHours(1))
        loop.tick()
        assertEquals(2, store.current()!!.version)
    }

    @Test
    fun `an idle poll is a tick, and a lost ticket says so`() {
        val loop = loop()
        assertEquals(Step.Idle, (loop.tick() as GatewayLoop.Tick.Ran).step)
        backend.ticketRequired = true
        assertEquals(GatewayLoop.Tick.NoTicket, loop.tick())
    }

    private fun loop(
        integrity: () -> String? = { null },
        balances: BalanceChecker = BalanceChecker { null },
        outbox: SmsOutbox = SmsOutbox(File(folder.root, "outbox.bin"), cipher),
        scripts: MenuScriptStore = MenuScriptStore(File(folder.root, "menu-script.json"), commandKey.keys.public),
    ): GatewayLoop {
        val api = tls.api()
        val tickets = TicketManager(api, signer, attestor)
        return GatewayLoop(
            api = api,
            signer = signer,
            tickets = tickets,
            processor =
                CommandProcessor(
                    api,
                    signer,
                    tickets,
                    CommandVerifier(commandKey.keys.public, "device-1"),
                    Journal(File(folder.root, "journal.bin"), cipher),
                    CountingExecutor(),
                ),
            uploader = SmsUploader(outbox, api, signer),
            scripts = scripts,
            balances = balances,
            integrity = integrity,
            clock = clock,
        )
    }

    private fun sms(
        kind: SmsKind,
        transactionId: String,
    ) = SmsEvent(
        dedupeKey = transactionId,
        sender = "127",
        receivedAt = clock.instant(),
        body = "Dear customer, ${kind.name} $transactionId",
        parsed = TelebirrSms(kind, "5.00", null, null, transactionId, null, null, null, null, null),
        timeSuspect = false,
        source = SmsSource.BROADCAST,
    )

    private fun script(version: Int) =
        JSONObject(File(System.getProperty("menu.scripts")!!, "telebirr.json").readText()).put("version", version).toString()

    private fun envelope(
        script: String,
        signer: CommandSigner,
    ): String {
        val bytes = script.toByteArray(Charsets.UTF_8)
        val b64 = Base64.getUrlEncoder().withoutPadding()
        return JSONObject()
            .put(
                "script",
                b64.encodeToString(bytes),
            ).put("signature", b64.encodeToString(sign(signer.keys, bytes)))
            .toString()
    }

    private class CountingBalances(
        private val balance: String,
    ) : BalanceChecker {
        var calls = 0

        override fun check(): String {
            calls++
            return balance
        }
    }

    private class MovingClock(
        private var now: Instant,
    ) : Clock() {
        fun advance(by: Duration) {
            now = now.plus(by)
        }

        override fun instant(): Instant = now

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this
    }
}
