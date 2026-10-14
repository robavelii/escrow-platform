package et.escrow.ussdmanager.ussd

import et.escrow.ussdmanager.command.Command
import et.escrow.ussdmanager.command.CommandExecutor
import et.escrow.ussdmanager.command.CommandType
import et.escrow.ussdmanager.command.ExecutionResult
import et.escrow.ussdmanager.command.ExecutionResult.Status
import et.escrow.ussdmanager.sms.SmsEvent
import et.escrow.ussdmanager.sms.SmsIngest
import et.escrow.ussdmanager.sms.SmsKind
import java.time.Clock
import java.time.Duration
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Executes PAYOUT commands over USSD with the installed [MenuScript] (DEVICE_GATEWAY_PLAN §3 and §4):
 *
 * - Refuses to start (FAILED, nothing dialled) without a script at the version the command names, with any other
 *   accessibility service enabled, or without a PIN.
 * - Before the PIN: any unexpected screen, or a confirmation that does not show exactly the command's recipient and
 *   amount, cancels the session. FAILED: nothing was sent.
 * - After the PIN step begins: anything unexpected is UNKNOWN. It is never retried here.
 * - The closing screen ("your request is being processed") is not proof. The payout is SUCCEEDED only when the debit
 *   SMS for that amount and recipient arrives within [smsTimeout]; otherwise UNKNOWN, and the backend resolves it.
 */
class UssdCommandExecutor(
    private val scripts: () -> MenuScript?,
    private val driver: UssdDriver,
    private val pins: PinVault,
    private val otherAccessibilityServices: () -> List<String>,
    private val sms: SmsIngest,
    private val stepTimeout: Duration = Duration.ofSeconds(30),
    private val smsTimeout: Duration = Duration.ofMinutes(3),
    private val clock: Clock = Clock.systemUTC(),
) : CommandExecutor {
    override fun supports(type: CommandType) = type == CommandType.PAYOUT && scripts()?.flows?.get(type)?.complete == true

    override fun execute(
        command: Command,
        ussdDone: () -> Unit,
    ): ExecutionResult {
        val script = scripts() ?: return failed("no menu script is installed")
        val wanted = command.payload["menuScript"]
        if (wanted != script.version.toString()) {
            return failed("the command expects menu script v$wanted; this device has v${script.version}")
        }
        val flow = script.flows[command.type]?.takeIf { it.complete } ?: return failed("the menu script has no ${command.type} flow")
        if (otherAccessibilityServices().isNotEmpty()) return failed("another accessibility service is enabled")
        if (!pins.isSet()) return failed("no PIN in the vault")

        val recipient = localNumber(command.payload.getValue("recipient"))
        val amount = command.payload.getValue("amount")
        val typed = mapOf("recipient" to recipient, "amount" to typedAmount(amount))
        val started = clock.instant()

        val debits = LinkedBlockingQueue<SmsEvent>()
        sms.subscribe { if (it.parsed.kind == SmsKind.DEBIT) debits += it }.use {
            val outcome = FlowRunner(script, driver, stepTimeout).run(flow, typed, pins::withPin)
            val evidence = mapOf("transcript" to outcome.transcript.joinToString("\n---\n"), "menuScript" to script.version.toString())
            return when (outcome) {
                is FlowOutcome.AbortedBeforePin -> ExecutionResult(Status.FAILED, outcome.reason, evidence)
                is FlowOutcome.LostAfterPin -> ExecutionResult(Status.UNKNOWN, outcome.reason, evidence)
                is FlowOutcome.ReachedPin -> ExecutionResult(Status.FAILED, "dry run", evidence)
                is FlowOutcome.Completed -> {
                    ussdDone()
                    val named = outcome.captured["name"]?.let { mapOf("recipientName" to it) }.orEmpty()
                    val debit =
                        awaitDebit(debits, amount, recipient, outcome.captured["name"], started)
                            ?: return ExecutionResult(Status.UNKNOWN, "no debit SMS from 127 within $smsTimeout", evidence + named)
                    val sms = debit.parsed
                    ExecutionResult(
                        Status.SUCCEEDED,
                        null,
                        evidence + named +
                            listOfNotNull(
                                sms.transactionId?.let { "transactionId" to it },
                                sms.serviceFee?.let { "serviceFee" to it },
                                sms.vat?.let { "vat" to it },
                                "smsDedupeKey" to debit.dedupeKey,
                            ),
                    )
                }
            }
        }
    }

    /**
     * The debit SMS for this payout. Every part must be positively shown, never assumed: the same amount, a recipient
     * number that fits (possibly masked), a recipient name that agrees with the confirmation screen, and a date inside
     * this session. A debit SMS missing any of them (an airtime or merchant debit of the same amount, say) is not
     * evidence, and the payout stays UNKNOWN.
     */
    private fun awaitDebit(
        debits: LinkedBlockingQueue<SmsEvent>,
        amount: String,
        recipient: String,
        shownName: String?,
        started: java.time.Instant,
    ): SmsEvent? {
        val deadline = System.nanoTime() + smsTimeout.toNanos()
        while (true) {
            val left = deadline - System.nanoTime()
            if (left <= 0) return null
            val event = debits.poll(left, TimeUnit.NANOSECONDS) ?: return null
            val sms = event.parsed
            val sameAmount = sms.amount?.let(FlowRunner::centimes) == FlowRunner.centimes(amount)
            val afterStart = sms.occurredAt?.toInstant()?.let { !it.isBefore(started.minus(CLOCK_SKEW)) } == true && !event.timeSuspect
            if (sameAmount &&
                afterStart &&
                phoneMatches(sms.counterpartyPhone, recipient) &&
                nameMatches(sms.counterpartyName, shownName)
            ) {
                return event
            }
        }
    }

    private fun failed(reason: String) = ExecutionResult(Status.FAILED, reason)

    companion object {
        private val CLOCK_SKEW: Duration = Duration.ofMinutes(2)

        /** The number as Telebirr's prompt takes it: `0` and nine digits. */
        fun localNumber(msisdn: String): String = if (msisdn.startsWith("251") && msisdn.length == 12) "0" + msisdn.drop(3) else msisdn

        /** Whole birr without decimals ("4950.00" → "4950"), otherwise two decimals ("12.5" → "12.50"). */
        fun typedAmount(amount: String): String {
            val cents = FlowRunner.centimes(amount) ?: throw IllegalArgumentException("invalid amount")
            return if (cents % 100 == 0L) (cents / 100).toString() else "%d.%02d".format(cents / 100, cents % 100)
        }

        /**
         * Whether an SMS's counterparty number fits [local] (`09…`). The SMS may show it in full (`2519…`), masked
         * internationally (`2519****1234`) or masked locally (`0944****97`). No number is no match.
         */
        fun phoneMatches(
            shown: String?,
            local: String,
        ): Boolean {
            if (shown == null) return false
            val forms = listOf(local, "251" + local.drop(1))
            return forms.any { form -> form.length == shown.length && shown.indices.all { shown[it] == '*' || shown[it] == form[it] } }
        }

        /**
         * Whether the SMS names the account holder the confirmation screen showed. The screen may show fewer names
         * ("ROBEL" for "ROBEL FEKADU"): every word it shows must appear in the SMS. No name in the SMS is no match.
         */
        fun nameMatches(
            sms: String?,
            screen: String?,
        ): Boolean {
            val smsWords =
                sms
                    ?.uppercase()
                    ?.split(Regex("""\s+"""))
                    ?.filter { it.isNotEmpty() }
                    ?.toSet() ?: return false
            val screenWords = screen?.uppercase()?.split(Regex("""\s+"""))?.filter { it.isNotEmpty() } ?: return false
            return screenWords.isNotEmpty() && screenWords.all { it in smsWords }
        }
    }
}
