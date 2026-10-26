package et.escrow.ussdmanager.ussd

import et.escrow.ussdmanager.channel.testCipher
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNull

class UssdBalanceCheckerTest {
    @get:Rule val folder = TemporaryFolder()

    private val vault by lazy { PinVault(File(folder.root, "pin.bin"), testCipher()).also { it.store("1357".toCharArray()) } }

    private val screens =
        listOf(
            UssdScreen(
                "Welcome to telebirr\n0 .Change PIN\n2 .Send Money\n99 .Next\n",
                acceptsInput = true,
                buttons = listOf("CANCEL", "SEND"),
            ),
            UssdScreen("Please select:\n1 .My Account\n2 .Settings\n", acceptsInput = true, buttons = listOf("CANCEL", "SEND")),
            UssdScreen("My Account\n1 .Query Balance\n2 .Mini Statement\n", acceptsInput = true, buttons = listOf("CANCEL", "SEND")),
            UssdScreen("Enter PIN", acceptsInput = true, buttons = listOf("CANCEL", "SEND")),
            UssdScreen("Your balance is ETB 4,624.92\n", acceptsInput = false, buttons = listOf("OK")),
        )

    /** The committed script with its BALANCE_CHECK flow completed by the closing screen a recording would add. */
    private fun recordedScript(): MenuScript {
        val json = JSONObject(File(System.getProperty("menu.scripts")!!, "telebirr.json").readText())
        json
            .getJSONObject("flows")
            .getJSONArray("BALANCE_CHECK")
            .put(JSONObject().put("expect", "^Your balance is ETB (?<balance>\\d[\\d,]*\\.\\d{2})").put("final", true))
        return MenuScript.parse(json.toString())
    }

    @Test
    fun `reads the balance off the closing screen, entering the PIN from the vault`() {
        val telebirr = FakeTelebirr(screens)
        val checker = UssdBalanceChecker({ recordedScript() }, telebirr, vault, { emptyList() })
        assertEquals("4624.92", checker.check())
        assertEquals("1357", telebirr.pinTyped)
        assertEquals(listOf("99", "1", "1", "<pin>"), telebirr.answers)
        assertEquals(listOf("OK"), telebirr.pressed, "the closing screen is dismissed")
    }

    @Test
    fun `no check while the flow is unrecorded, without a PIN, or beside another accessibility service`() {
        val telebirr = FakeTelebirr(screens)
        assertNull(
            UssdBalanceChecker({ committedScript() }, telebirr, vault, { emptyList() }).check(),
            "the committed flow stops at the PIN",
        )
        assertNull(UssdBalanceChecker({ recordedScript() }, telebirr, vault, { listOf("com.example/.Reader") }).check())
        val empty = PinVault(File(folder.root, "none.bin"), testCipher())
        assertNull(UssdBalanceChecker({ recordedScript() }, telebirr, empty, { emptyList() }).check())
        assertEquals(0, telebirr.dialled, "nothing was dialled")
    }

    @Test
    fun `balances are read as plain amounts`() {
        assertEquals("4624.92", UssdBalanceChecker.plain("4,624.92"))
        assertEquals("12.50", UssdBalanceChecker.plain("ETB 12.5"))
        assertNull(UssdBalanceChecker.plain("n/a"))
    }
}
