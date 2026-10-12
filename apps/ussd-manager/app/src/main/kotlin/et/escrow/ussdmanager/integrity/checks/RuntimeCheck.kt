package et.escrow.ussdmanager.integrity.checks

import et.escrow.ussdmanager.integrity.CheckResult
import et.escrow.ussdmanager.integrity.IntegrityCheck

data class RuntimeState(
    val debuggerAttached: Boolean,
    val appDebuggable: Boolean,
    val adbEnabled: Boolean,
)

/** Denies when a debugger is attached, the build is debuggable, or USB debugging is on. */
class RuntimeCheck(
    private val state: () -> RuntimeState,
) : IntegrityCheck {
    override val name = "runtime"

    override fun run(): CheckResult {
        val s = state()
        return when {
            s.debuggerAttached -> CheckResult.Fail("debugger attached")
            s.appDebuggable -> CheckResult.Fail("app is debuggable")
            s.adbEnabled -> CheckResult.Fail("USB debugging is enabled")
            else -> CheckResult.Pass
        }
    }
}
