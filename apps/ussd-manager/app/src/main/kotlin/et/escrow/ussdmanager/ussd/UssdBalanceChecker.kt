package et.escrow.ussdmanager.ussd

import et.escrow.ussdmanager.command.CommandType

/** Reads the wallet balance. Null when it cannot now (no recorded flow, no PIN, another accessibility service on). */
fun interface BalanceChecker {
    fun check(): String?
}

/**
 * A `*127#` balance check (DEVICE_API.md, "Deposits"): the menu script's BALANCE_CHECK flow, whose closing screen must
 * show the balance as `(?<balance>…)`. Until that screen is recorded the flow is incomplete and no check runs, so the
 * backend leaves device deposits to operators rather than trusting the balance an SMS claims.
 *
 * Nothing moves money here, but the PIN is entered, so the same rules hold as for payouts: no other accessibility
 * service, and the PIN only from the vault.
 */
class UssdBalanceChecker(
    private val scripts: () -> MenuScript?,
    private val driver: UssdDriver,
    private val pins: PinVault,
    private val otherAccessibilityServices: () -> List<String>,
) : BalanceChecker {
    override fun check(): String? {
        val script = scripts() ?: return null
        val flow = script.flows[CommandType.BALANCE_CHECK]?.takeIf { it.complete } ?: return null
        if (otherAccessibilityServices().isNotEmpty() || !pins.isSet()) return null
        val outcome = FlowRunner(script, driver).run(flow, emptyMap(), pins::withPin)
        val shown = (outcome as? FlowOutcome.Completed)?.captured?.get("balance") ?: return null
        return plain(shown)
    }

    companion object {
        /** "4,624.92" or "4624.9" → "4624.92"; null when it is not an amount. */
        fun plain(shown: String): String? {
            val centimes = FlowRunner.centimes(shown.replace("ETB", "").trim()) ?: return null
            return "%d.%02d".format(centimes / 100, centimes % 100)
        }
    }
}
