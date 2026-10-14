package et.escrow.ussdmanager.ussd

import et.escrow.ussdmanager.command.CommandType
import org.json.JSONObject
import java.io.File
import java.time.Duration

private val scriptsDir = File(System.getProperty("menu.scripts") ?: error("menu.scripts is not set"))

/** The menu script as committed in `apps/ussd-manager/menu-scripts/telebirr.json`. */
fun committedScript(): MenuScript = MenuScript.parse(File(scriptsDir, "telebirr.json").readText())

/** The screens recorded from the real `*127#` menu, with the placeholders filled in. */
fun recordedScreens(
    flow: CommandType,
    recipient: String,
    name: String,
    amount: String,
): List<UssdScreen> {
    val screens = JSONObject(File(scriptsDir, "telebirr.recordings.json").readText()).getJSONObject("flows").getJSONArray(flow.name)
    return (0 until screens.length()).map { i ->
        val s = screens.getJSONObject(i)
        val buttons = s.getJSONArray("buttons")
        UssdScreen(
            message =
                s
                    .getString("message")
                    .replace("{recipient}", recipient)
                    .replace("{name}", name)
                    .replace("{amount}", amount),
            acceptsInput = s.getBoolean("input"),
            buttons = (0 until buttons.length()).map(buttons::getString),
        )
    }
}

/**
 * Plays Telebirr from a list of screens: each answer moves to the next screen. [afterReply] can replace what follows a
 * given answer (e.g. silence after the PIN); [onClose] runs when the closing screen's OK is pressed (an SMS arriving).
 */
class FakeTelebirr(
    private val screens: List<UssdScreen>,
) : UssdDriver {
    val answers = mutableListOf<String>()
    var pinTyped: String? = null
    var dialled = 0
    var cancelled = false
    val pressed = mutableListOf<String>()
    var silentFrom: Int = Int.MAX_VALUE
    var onClose: () -> Unit = {}
    private var index = -1

    override fun dial(code: String) {
        check(code == "*127#")
        dialled++
        index = 0
    }

    override fun awaitScreen(
        previous: UssdScreen?,
        timeout: Duration,
    ): UssdScreen? = if (index in 0 until minOf(screens.size, silentFrom)) screens[index] else null

    override fun reply(text: CharSequence) {
        check(index >= 0 && screens[index].acceptsInput) { "nothing to answer" }
        if (screens[index].text == "Enter PIN") {
            pinTyped = text.toString()
            answers += "<pin>"
        } else {
            answers += text.toString()
        }
        index++
    }

    override fun press(button: String) {
        pressed += button
        index = -1
        onClose()
    }

    override fun cancel() {
        cancelled = true
        index = -1
    }
}
