package et.escrow.ussdmanager.ussd

import et.escrow.ussdmanager.command.CommandType
import et.escrow.ussdmanager.sms.SmsEvent
import et.escrow.ussdmanager.sms.SmsIngest
import et.escrow.ussdmanager.sms.SmsKind
import java.time.Clock
import java.time.Duration
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Reads the wallet balance. Null when it cannot now (no recorded flow, no PIN, another accessibility service on). */
fun interface BalanceChecker {
    fun check(): String?
}

/**
 * A `*127#` balance check (DEVICE_API.md, "Deposits"). Telebirr never shows the balance on screen: Query Balance closes
 * with "Your request is being processed" and the balance arrives as an SMS from 127. So the check runs the menu
 * script's BALANCE_CHECK flow and then takes the balance SMS that answers it: one received after this check started,
 * within [smsTimeout]. An SMS alone is as spoofable as any SMS, but one that must answer a query this phone just made,
 * within seconds, is far harder to fake; wallet reconciliation and Verify.ET remain the checks behind it.
 *
 * Nothing moves money here, but the PIN is entered, so the same rules hold as for payouts: no other accessibility
 * service, and the PIN only from the vault.
 */
class UssdBalanceChecker(
    private val scripts: () -> MenuScript?,
    private val driver: UssdDriver,
    private val pins: PinVault,
    private val otherAccessibilityServices: () -> List<String>,
    private val sms: SmsIngest,
    private val smsTimeout: Duration = Duration.ofMinutes(2),
    private val clock: Clock = Clock.systemUTC(),
) : BalanceChecker {
    override fun check(): String? {
        val script = scripts() ?: return null
        val flow = script.flows[CommandType.BALANCE_CHECK]?.takeIf { it.complete } ?: return null
        if (otherAccessibilityServices().isNotEmpty() || !pins.isSet()) return null
        val started = clock.instant()
        val answers = LinkedBlockingQueue<SmsEvent>()
        sms
            .subscribe { event ->
                val reading = event.parsed.kind == SmsKind.BALANCE && event.parsed.balance != null
                if (reading && !event.receivedAt.isBefore(started.minus(CLOCK_SKEW))) answers += event
            }.use {
                val outcome = FlowRunner(script, driver).run(flow, emptyMap(), pins::withPin)
                (outcome as? FlowOutcome.Completed)?.captured?.get("balance")?.let { return plain(it) }
                if (outcome !is FlowOutcome.Completed) return null
                val answer = answers.poll(smsTimeout.toMillis(), TimeUnit.MILLISECONDS) ?: return null
                return answer.parsed.balance?.let(::plain)
            }
    }

    companion object {
        /** The phone's clock and the SMS centre's may disagree by this much. */
        private val CLOCK_SKEW: Duration = Duration.ofSeconds(30)

        /** "4,624.92" or "4624.9" → "4624.92"; null when it is not an amount. */
        fun plain(shown: String): String? {
            val centimes = FlowRunner.centimes(shown.replace("ETB", "").trim()) ?: return null
            return "%d.%02d".format(centimes / 100, centimes % 100)
        }
    }
}
