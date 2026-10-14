package et.escrow.ussdmanager.ussd

import et.escrow.ussdmanager.channel.testCipher
import et.escrow.ussdmanager.command.Command
import et.escrow.ussdmanager.command.CommandType
import et.escrow.ussdmanager.command.ExecutionResult.Status
import et.escrow.ussdmanager.sms.SmsIngest
import et.escrow.ussdmanager.sms.SmsOutbox
import et.escrow.ussdmanager.sms.SmsSource
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UssdCommandExecutorTest {
    @get:Rule val folder = TemporaryFolder()

    private val recipient = "0911223344"
    private val name = "SAMUEL TADESSE"
    private val pin = "246810"
    private val cipher = testCipher()
    private val vault by lazy { PinVault(File(folder.root, "pin.bin"), cipher).also { it.store(pin.toCharArray()) } }
    private val ingest by lazy { SmsIngest(SmsOutbox(File(folder.root, "sms.bin"), cipher)) }
    private var others = emptyList<String>()

    private fun command(
        amount: String = "1.00",
        to: String = "251911223344",
        script: String = "1",
    ) = Command(
        UUID.randomUUID().toString(),
        CommandType.PAYOUT,
        Instant.now(),
        Instant.now().plusSeconds(300),
        mapOf(
            "intentId" to UUID.randomUUID().toString(),
            "recipient" to to,
            "amount" to amount,
            "currency" to "ETB",
            "menuScript" to script,
        ),
    )

    private fun telebirr(
        shownAmount: String = "1",
        edit: (MutableList<UssdScreen>) -> Unit = {},
    ) = FakeTelebirr(recordedScreens(CommandType.PAYOUT, recipient, name, shownAmount).toMutableList().also(edit))

    private fun executor(
        driver: UssdDriver,
        script: MenuScript? = committedScript(),
        smsTimeout: Duration = Duration.ofSeconds(2),
    ) = UssdCommandExecutor({ script }, driver, vault, { others }, ingest, Duration.ofSeconds(1), smsTimeout)

    /** The debit SMS Telebirr sends after a payout, for [amount] to the masked recipient. */
    private fun debitSms(
        amount: String = "1.00",
        to: String = "$name (0911****44)",
        dated: Boolean = true,
        transaction: String = "DJE4KQ7M2P",
    ) {
        val at = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss").format(Instant.now().atOffset(ZoneOffset.ofHours(3)))
        val on = if (dated) " on $at" else ""
        ingest.accept(
            "127",
            "Dear Hana \nYou have transferred ETB $amount to $to$on. Your transaction number is $transaction. " +
                "The service fee is  ETB 0.87 and  15% VAT on the service fee is ETB 0.13. " +
                "Your current E-Money Account  balance is ETB 152.60 " +
                "\n\nThank you for using telebirr\nEthio telecom",
            Instant.now(),
            SmsSource.BROADCAST,
        )
    }

    private fun replaceScreen(
        screens: MutableList<UssdScreen>,
        startsWith: String,
        message: String,
    ) {
        val i = screens.indexOfFirst { it.text.startsWith(startsWith) }
        screens[i] = screens[i].copy(message = message)
    }

    @Test
    fun `a payout follows the recorded menu, checks both confirmations and succeeds on its debit SMS`() {
        val telebirr = telebirr().apply { onClose = { debitSms() } }
        var ussdDone = false
        val result = executor(telebirr).execute(command()) { ussdDone = true }

        assertEquals(Status.SUCCEEDED, result.status, result.reason)
        assertEquals(listOf("2", "1", "1", recipient, "1", "1", "Escrow payout", "1", "<pin>"), telebirr.answers)
        assertEquals(pin, telebirr.pinTyped)
        assertEquals(listOf("OK"), telebirr.pressed, "the closing popup is dismissed")
        assertTrue(ussdDone)
        assertEquals("DJE4KQ7M2P", result.evidence["transactionId"])
        assertEquals(name, result.evidence["recipientName"])
        assertEquals("0.87", result.evidence["serviceFee"])
        val transcript = result.evidence.getValue("transcript")
        assertTrue("You are sending" in transcript)
        assertFalse(recipient in transcript || name in transcript || pin in transcript, transcript)
    }

    @Test
    fun `the closing screen alone is not success, the payout is UNKNOWN without its debit SMS`() {
        val telebirr = telebirr()
        var ussdDone = false
        val result = executor(telebirr, smsTimeout = Duration.ofMillis(200)).execute(command()) { ussdDone = true }
        assertEquals(Status.UNKNOWN, result.status)
        assertTrue(ussdDone)
        assertEquals(pin, telebirr.pinTyped)
    }

    @Test
    fun `a debit SMS for another amount or recipient is not this payout's evidence`() {
        val telebirr = telebirr().apply { onClose = { debitSms(amount = "2.00") } }
        assertEquals(Status.UNKNOWN, executor(telebirr, smsTimeout = Duration.ofMillis(300)).execute(command()) {}.status)
        assertFalse(UssdCommandExecutor.phoneMatches(null, recipient), "no number is no match")
        assertTrue(UssdCommandExecutor.phoneMatches("0911****44", recipient))
        assertTrue(UssdCommandExecutor.phoneMatches("2519****3344", recipient))
        assertTrue(UssdCommandExecutor.phoneMatches("251911223344", recipient))
        assertFalse(UssdCommandExecutor.phoneMatches("0911****45", recipient))
        assertFalse(UssdCommandExecutor.phoneMatches("2519****3345", recipient))
    }

    @Test
    fun `a debit SMS that does not positively name this payout's recipient and time is not evidence`() {
        val cases =
            mapOf(
                "no recipient number (a merchant or airtime debit)" to
                    { debitSms(to = "Ethio telecom airtime", transaction = "DJE4KQ7M2A") },
                "another recipient name" to { debitSms(to = "ABEBE KEBEDE (0911****44)", transaction = "DJE4KQ7M2B") },
                "no date" to { debitSms(dated = false, transaction = "DJE4KQ7M2C") },
            )
        for ((case, sms) in cases) {
            var stored = 0
            ingest.subscribe { stored++ }
            val telebirr = telebirr().apply { onClose = sms }
            assertEquals(Status.UNKNOWN, executor(telebirr, smsTimeout = Duration.ofMillis(300)).execute(command()) {}.status, case)
            assertEquals(1, stored, "$case: the SMS was stored and seen, and still not taken as evidence")
        }
        assertTrue(UssdCommandExecutor.nameMatches("ROBEL FEKADU", "ROBEL"), "the screen may show fewer names")
        assertTrue(UssdCommandExecutor.nameMatches("Samuel Tadesse", "SAMUEL TADESSE"))
        assertFalse(UssdCommandExecutor.nameMatches("ROBELA FEKADU", "ROBEL"))
        assertFalse(UssdCommandExecutor.nameMatches(null, "ROBEL"))
        assertFalse(UssdCommandExecutor.nameMatches("ROBEL FEKADU", null))
    }

    @Test
    fun `a recipient on the confirmation that differs from the command aborts before the PIN`() {
        val telebirr = telebirr { replaceScreen(it, "To ", "To 0911223345 $name\nConfirm:\n1. OK\n0. Cancel") }
        val result = executor(telebirr).execute(command()) {}
        assertEquals(Status.FAILED, result.status)
        assertEquals("the confirmation shows a different recipient than the command", result.reason)
        assertNull(telebirr.pinTyped)
        assertTrue(telebirr.cancelled)
    }

    @Test
    fun `an amount on the final confirmation that differs from the command aborts before the PIN`() {
        for (shown in listOf("10", "1.01", "0.99", "100")) {
            val telebirr = telebirr(shownAmount = shown)
            val result = executor(telebirr).execute(command(amount = "1.00")) {}
            assertEquals(Status.FAILED, result.status, shown)
            assertEquals("the confirmation shows a different amount than the command", result.reason)
            assertNull(telebirr.pinTyped, shown)
        }
        // The same amount written differently is the same amount.
        val telebirr = telebirr(shownAmount = "4,950.00").apply { onClose = { debitSms(amount = "4,950.00") } }
        assertEquals(Status.SUCCEEDED, executor(telebirr).execute(command(amount = "4950.00")) {}.status)
        assertEquals("4950", telebirr.answers[5], "whole birr is typed without decimals")
    }

    @Test
    fun `added or renumbered menu items need no new script`() {
        val telebirr =
            telebirr {
                it[0] =
                    it[0].copy(
                        message =
                            "Welcome to telebirr\n0 .Change PIN\n1 .Financial Services\n2 .Pay Bills\n" +
                                "3 .Airtime/Package\n5 .Send Money\n99 .Next",
                    )
            }.apply { onClose = { debitSms() } }
        assertEquals(Status.SUCCEEDED, executor(telebirr).execute(command()) {}.status)
        assertEquals("5", telebirr.answers.first())
    }

    @Test
    fun `a changed or unexpected screen before the PIN aborts, and nothing is sent`() {
        val changed = telebirr { replaceScreen(it, "Enter Amount", "Please enter the amount to send") }
        val result = executor(changed).execute(command()) {}
        assertEquals(Status.FAILED, result.status)
        assertEquals("unexpected screen at step 6", result.reason)
        assertNull(changed.pinTyped)
        assertTrue(changed.cancelled)

        val refused = telebirr { replaceScreen(it, "Enter Amount", "Insufficient balance. Your request cannot be processed.") }
        assertEquals("refused by the operator at step 6", executor(refused).execute(command()) {}.reason)
        assertNull(refused.pinTyped)
    }

    @Test
    fun `anything unexpected once the PIN is entered is UNKNOWN`() {
        val silent = telebirr().apply { silentFrom = 9 }
        val lost = executor(silent).execute(command()) {}
        assertEquals(Status.UNKNOWN, lost.status)
        assertEquals("no USSD screen at step 10", lost.reason)
        assertEquals(pin, silent.pinTyped)

        val strange = telebirr { replaceScreen(it, "Your request", "Session expired") }
        assertEquals(Status.UNKNOWN, executor(strange).execute(command()) {}.status)
    }

    @Test
    fun `nothing is dialled without the right script, without a PIN, or with another accessibility service on`() {
        val wrongVersion = telebirr()
        assertEquals(
            "the command expects menu script v2; this device has v1",
            executor(wrongVersion).execute(command(script = "2")) {}.reason,
        )
        assertEquals(0, wrongVersion.dialled)

        val noScript = telebirr()
        assertEquals(Status.FAILED, executor(noScript, script = null).execute(command()) {}.status)
        assertEquals(0, noScript.dialled)

        others = listOf("com.example.screenreader/.Service")
        val watched = telebirr()
        assertEquals("another accessibility service is enabled", executor(watched).execute(command()) {}.reason)
        assertEquals(0, watched.dialled)
        others = emptyList()

        vault.clear()
        val noPin = telebirr()
        assertEquals("no PIN in the vault", executor(noPin).execute(command()) {}.reason)
        assertEquals(0, noPin.dialled)
    }

    @Test
    fun `only payouts run, and only with a complete flow`() {
        val executor = executor(telebirr())
        assertTrue(executor.supports(CommandType.PAYOUT))
        assertFalse(executor.supports(CommandType.BALANCE_CHECK), "its result screen is not recorded yet")
        assertFalse(executor(telebirr(), script = null).supports(CommandType.PAYOUT))
    }

    @Test
    fun `a dry run stops at the PIN prompt without asking the vault`() {
        val telebirr = telebirr()
        val outcome =
            FlowRunner(committedScript(), telebirr).run(
                committedScript().flows.getValue(CommandType.PAYOUT),
                mapOf("recipient" to recipient, "amount" to "1"),
                { error("the PIN must not be read in a dry run") },
                dryRun = true,
            )
        assertTrue(outcome is FlowOutcome.ReachedPin)
        assertNull(telebirr.pinTyped)
        assertTrue(telebirr.cancelled)
    }

    @Test
    fun `numbers and amounts are typed the way the menu takes them`() {
        assertEquals("0911223344", UssdCommandExecutor.localNumber("251911223344"))
        assertEquals("0711223344", UssdCommandExecutor.localNumber("251711223344"))
        assertEquals("0911223344", UssdCommandExecutor.localNumber("0911223344"))
        assertEquals("4950", UssdCommandExecutor.typedAmount("4950.00"))
        assertEquals("12.50", UssdCommandExecutor.typedAmount("12.5"))
        assertEquals(495000L, FlowRunner.centimes("4,950.00"))
        assertNull(FlowRunner.centimes("1e3"))
    }
}
