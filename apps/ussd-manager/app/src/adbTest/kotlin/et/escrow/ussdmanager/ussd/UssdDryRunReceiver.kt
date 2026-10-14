package et.escrow.ussdmanager.ussd

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import et.escrow.ussdmanager.command.CommandType

/**
 * adbTest only. Walks a flow of the bundled (unsigned, test-build-only) menu script on the real phone and stops at
 * the PIN prompt without entering anything, then reports the redacted transcript as the broadcast's result:
 *
 *     adb shell am broadcast -a et.escrow.ussdmanager.adbtest.USSD_DRY_RUN \
 *         --es flow PAYOUT --es recipient 09XXXXXXXX --es amount 1
 */
class UssdDryRunReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        val pending = goAsync()
        val app = context.applicationContext
        Thread {
            val result =
                runCatching {
                    val script =
                        MenuScript.parse(
                            app.assets
                                .open("telebirr.json")
                                .bufferedReader()
                                .use { it.readText() },
                        )
                    val flow = script.flows.getValue(CommandType.valueOf(intent.getStringExtra("flow") ?: "PAYOUT"))
                    val typed =
                        listOfNotNull(
                            intent.getStringExtra("recipient")?.let { "recipient" to UssdCommandExecutor.localNumber(it) },
                            intent.getStringExtra("amount")?.let { "amount" to UssdCommandExecutor.typedAmount(it) },
                        ).toMap()
                    val outcome = FlowRunner(script, AccessibilityUssdDriver(app)).run(flow, typed, { error("dry run") }, dryRun = true)
                    // Class names are minified in this build, so the outcome is named here.
                    val label =
                        when (outcome) {
                            is FlowOutcome.ReachedPin -> "REACHED_PIN"
                            is FlowOutcome.AbortedBeforePin -> "ABORTED_BEFORE_PIN: ${outcome.reason}"
                            is FlowOutcome.LostAfterPin -> "LOST_AFTER_PIN: ${outcome.reason}"
                            is FlowOutcome.Completed -> "COMPLETED"
                        }
                    "$label\n" + outcome.transcript.joinToString("\n---\n")
                }.getOrElse { "error: ${it.javaClass.simpleName}: ${it.message}" }
            pending.resultData = result
            pending.finish()
        }.start()
    }
}
