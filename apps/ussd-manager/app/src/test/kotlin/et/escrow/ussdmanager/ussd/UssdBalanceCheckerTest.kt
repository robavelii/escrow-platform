package et.escrow.ussdmanager.ussd

import et.escrow.ussdmanager.channel.testCipher
import et.escrow.ussdmanager.sms.SmsIngest
import et.escrow.ussdmanager.sms.SmsOutbox
import et.escrow.ussdmanager.sms.SmsSource
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Duration
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Query Balance closes with "being processed"; the balance comes in the SMS from 127 that answers it. */
class UssdBalanceCheckerTest {
    @get:Rule val folder = TemporaryFolder()

    private val cipher = testCipher()
    private val vault by lazy { PinVault(File(folder.root, "pin.bin"), cipher).also { it.store("1357".toCharArray()) } }
    private val ingest by lazy { SmsIngest(SmsOutbox(File(folder.root, "outbox.bin"), cipher)) }

    private val answer =
        "Dear \nYour telebirr Customer E-Money Account Balance is : ETB 1,234.56\nCustomer Incentive Account Balance is : ETB 12.00\n" +
            "Thank you for using telebirr\nEthio telecom"

    private fun screens() =
        listOf(
            UssdScreen(
                "Welcome to telebirr\n0 .Change PIN\n2 .Send Money\n99 .Next\n",
                acceptsInput = true,
                buttons = listOf("CANCEL", "SEND"),
            ),
            UssdScreen("Please select:\n1 .My Account\n2 .Settings\n", acceptsInput = true, buttons = listOf("CANCEL", "SEND")),
            UssdScreen("My Account\n1 .Query Balance\n2 .Mini Statement\n", acceptsInput = true, buttons = listOf("CANCEL", "SEND")),
            UssdScreen("Enter PIN", acceptsInput = true, buttons = listOf("CANCEL", "SEND")),
            UssdScreen(
                "Your request is being processed. Please wait for the confirmation short message from 127.",
                acceptsInput = false,
                buttons = listOf("OK"),
            ),
        )

    private fun checker(
        telebirr: FakeTelebirr,
        pins: PinVault = vault,
        others: List<String> = emptyList(),
    ) = UssdBalanceChecker({ committedScript() }, telebirr, pins, { others }, ingest, smsTimeout = Duration.ofMillis(300))

    @Test
    fun `reads the balance from the SMS that answers the query, entering the PIN from the vault`() {
        val telebirr = FakeTelebirr(screens()).apply { onClose = { ingest.accept("127", answer, Instant.now(), SmsSource.BROADCAST) } }
        assertEquals("1234.56", checker(telebirr).check())
        assertEquals("1357", telebirr.pinTyped)
        assertEquals(listOf("99", "1", "1", "<pin>"), telebirr.answers)
        assertEquals(listOf("OK"), telebirr.pressed, "the processing screen is dismissed")
    }

    @Test
    fun `the same balance again is a new reading`() {
        val telebirr = FakeTelebirr(screens()).apply { onClose = { ingest.accept("127", answer, Instant.now(), SmsSource.BROADCAST) } }
        assertEquals("1234.56", checker(telebirr).check())
        assertEquals("1234.56", checker(telebirr).check(), "identical text, so a duplicate for upload, but it answers this check")
        assertEquals(1, ingest.let { SmsOutbox(File(folder.root, "outbox.bin"), cipher).pending().size }, "uploaded once")
    }

    @Test
    fun `an older balance SMS, or none, is no answer`() {
        val stale =
            FakeTelebirr(screens()).apply {
                onClose =
                    { ingest.accept("127", answer, Instant.now().minusSeconds(600), SmsSource.RESCAN) }
            }
        assertNull(checker(stale).check())
        assertNull(checker(FakeTelebirr(screens())).check(), "no SMS within the wait")
    }

    @Test
    fun `no check without a PIN or beside another accessibility service`() {
        val telebirr = FakeTelebirr(screens())
        assertNull(checker(telebirr, others = listOf("com.example/.Reader")).check())
        assertNull(checker(telebirr, pins = PinVault(File(folder.root, "none.bin"), cipher)).check())
        assertEquals(0, telebirr.dialled, "nothing was dialled")
    }

    @Test
    fun `balances are read as plain amounts`() {
        assertEquals("4624.92", UssdBalanceChecker.plain("4,624.92"))
        assertEquals("12.50", UssdBalanceChecker.plain("ETB 12.5"))
        assertNull(UssdBalanceChecker.plain("n/a"))
    }
}
