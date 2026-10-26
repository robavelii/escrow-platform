package et.escrow.ussdmanager.ussd

import java.nio.CharBuffer
import java.time.Duration

/** One USSD dialog as the phone shows it. The text typed into its input is never read back. */
data class UssdScreen(
    val message: String,
    val acceptsInput: Boolean,
    val buttons: List<String>,
) {
    /** The message with line endings, trailing spaces and blank lines normalised: what scripts match against. */
    val text: String =
        message
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")

    /** Numbered options such as `2 .Send Money`, `1.OK` or `00 .Main Menu`, as (number, label). */
    val options: List<Pair<String, String>>
        get() = text.lines().mapNotNull { OPTION.matchEntire(it)?.destructured?.let { (n, label) -> n to label.trim() } }

    private companion object {
        val OPTION = Regex("""^(\d{1,3})\s*\.\s*(.+)$""")
    }
}

/**
 * The phone's USSD session, whatever drives it: an AccessibilityService reading the dialer's dialog
 * ([AccessibilityUssdDriver]), or later a GSM modem speaking `AT+CUSD` (DEVICE_GATEWAY_PLAN §8). The executor only
 * ever talks to this interface.
 */
interface UssdDriver {
    /** Starts a session for [code] (e.g. `*127#`). */
    fun dial(code: String)

    /** The next screen that differs from [previous], or null when none appears within [timeout]. */
    fun awaitScreen(
        previous: UssdScreen?,
        timeout: Duration,
    ): UssdScreen?

    /** Types [text] into the current screen's input and sends it. [text] may be the PIN: never keep or log it. */
    fun reply(text: CharSequence)

    /** Presses [button] (e.g. `OK`) on the current screen. */
    fun press(button: String)

    /** Ends the session without answering: Cancel if offered, otherwise OK, otherwise back. */
    fun cancel()
}

/** What a run of a flow established. */
sealed interface FlowOutcome {
    val transcript: List<String>

    /** The flow reached its closing screen, which was then dismissed. */
    data class Completed(
        override val transcript: List<String>,
        val captured: Map<String, String>,
        val closing: String,
    ) : FlowOutcome

    /** Stopped before the PIN was entered: nothing was or can be executed. */
    data class AbortedBeforePin(
        override val transcript: List<String>,
        val reason: String,
    ) : FlowOutcome

    /** Stopped after the PIN step began: the operation may have gone through. */
    data class LostAfterPin(
        override val transcript: List<String>,
        val reason: String,
    ) : FlowOutcome

    /** A dry run stopped, as asked, at the PIN prompt without entering it. */
    data class ReachedPin(
        override val transcript: List<String>,
        val captured: Map<String, String>,
    ) : FlowOutcome
}

/**
 * Walks one [MenuScript.Flow] over a [UssdDriver]:
 *
 * - Every screen must match its step's `expect`, or the session is cancelled. Before the PIN that is a safe abort;
 *   from the moment the PIN step begins, anything unexpected (or no screen at all) means the outcome is unknown.
 * - A checked field (recipient, amount) shown on a confirmation screen must equal what was typed, exactly, or the
 *   session is cancelled before the PIN.
 * - The PIN comes from [pin] only at its step and goes straight to the driver; nothing here keeps or records it.
 * - The transcript holds screen texts with every typed or captured value replaced by its name.
 */
class FlowRunner(
    private val script: MenuScript,
    private val driver: UssdDriver,
    private val stepTimeout: Duration = Duration.ofSeconds(30),
) {
    fun run(
        flow: MenuScript.Flow,
        typed: Map<String, String>,
        pin: ((CharArray) -> Unit) -> Unit,
        dryRun: Boolean = false,
    ): FlowOutcome {
        val transcript = mutableListOf<String>()
        val captured = mutableMapOf<String, String>()
        var pinStarted = false

        fun stop(reason: String): FlowOutcome {
            runCatching { driver.cancel() }
            return if (pinStarted) {
                FlowOutcome.LostAfterPin(transcript, reason)
            } else {
                FlowOutcome.AbortedBeforePin(transcript, reason)
            }
        }

        driver.dial(script.code)
        var screen: UssdScreen? = driver.awaitScreen(null, stepTimeout)
        for ((index, step) in flow.steps.withIndex()) {
            val current = screen ?: return stop("no USSD screen at step ${index + 1}")
            val match = step.expect.find(current.text)
            // The account holder's name Telebirr shows for the recipient: evidence, and redacted from the transcript.
            // Captured before the screen is recorded, so the screen that first shows it is redacted too.
            if (match != null && "(?<name>" in step.expect.pattern) match.groups["name"]?.value?.let { captured["name"] = it.trim() }
            transcript += redact(current.text, typed + captured)
            if (match == null) return stop(unexpected(current, index))
            for (name in step.checks) {
                val shown = match.groups[name]?.value ?: return stop("step ${index + 1} shows no $name")
                val expected = typed.getValue(name)
                val same = if (name == "amount") centimes(shown) == centimes(expected) else shown == expected
                if (!same) return stop("the confirmation shows a different $name than the command")
            }
            when (val action = step.action) {
                is MenuScript.Action.Choose -> {
                    val options = current.options.filter { action.label.containsMatchIn(it.second) }
                    if (options.size != 1) return stop("step ${index + 1}: ${options.size} options match ${action.label.pattern}")
                    driver.reply(options.single().first)
                }
                is MenuScript.Action.Send ->
                    if (action.field == MenuScript.PIN) {
                        if (dryRun) {
                            runCatching { driver.cancel() }
                            return FlowOutcome.ReachedPin(transcript, captured)
                        }
                        // From here on the operation may execute: no abort is safe any more.
                        pinStarted = true
                        pin { digits -> driver.reply(CharBuffer.wrap(digits)) }
                    } else {
                        driver.reply(typed[action.field] ?: script.values.getValue(action.field))
                    }
                MenuScript.Action.Final -> {
                    // A balance check reads the balance off its closing screen.
                    if ("(?<balance>" in step.expect.pattern) match.groups["balance"]?.value?.let { captured["balance"] = it.trim() }
                    runCatching { driver.press(current.buttons.firstOrNull { it.equals("OK", ignoreCase = true) } ?: "OK") }
                    return FlowOutcome.Completed(transcript, captured, redact(current.text, typed + captured))
                }
            }
            screen = driver.awaitScreen(current, stepTimeout)
        }
        // A flow without a closing screen (incomplete) cannot be run for real.
        return stop("the flow ended without a closing screen")
    }

    private fun unexpected(
        screen: UssdScreen,
        index: Int,
    ): String {
        val refusal = script.failures.firstOrNull { it.containsMatchIn(screen.text) }
        return if (refusal != null) "refused by the operator at step ${index + 1}" else "unexpected screen at step ${index + 1}"
    }

    companion object {
        /** Replaces each known value (recipient, name, amount...) with its name, then masks any remaining long number. */
        fun redact(
            text: String,
            values: Map<String, String>,
        ): String {
            var out = text
            for ((name, value) in values.entries.sortedByDescending { it.value.length }) {
                if (value.length >= 2 && name != "amount") out = out.replace(value, "<$name>")
            }
            return out.replace(Regex("""\d{7,}""")) { "<number>" }
        }

        /** "4,950.00" or "4950" → 495000. Null when not an amount. */
        fun centimes(amount: String): Long? {
            val plain = amount.replace(",", "")
            if (!Regex("""^\d+(?:\.\d{1,2})?$""").matches(plain)) return null
            val whole = plain.substringBefore('.').toLong()
            val fraction = plain.substringAfter('.', "").padEnd(2, '0').toLong()
            return whole * 100 + fraction
        }
    }
}
