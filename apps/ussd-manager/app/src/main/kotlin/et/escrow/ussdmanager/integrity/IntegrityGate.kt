package et.escrow.ussdmanager.integrity

sealed interface CheckResult {
    data object Pass : CheckResult

    data class Fail(
        val reason: String,
    ) : CheckResult
}

interface IntegrityCheck {
    val name: String

    fun run(): CheckResult
}

sealed interface GateDecision {
    data object Allowed : GateDecision

    data class Denied(
        val failures: List<String>,
    ) : GateDecision
}

/**
 * Runs every integrity check and allows access only when all of them pass.
 *
 * Fail closed: a check that throws, or a gate with no checks, denies access. There is no override.
 */
class IntegrityGate(
    private val checks: List<IntegrityCheck>,
) {
    fun evaluate(): GateDecision {
        if (checks.isEmpty()) return GateDecision.Denied(listOf("no integrity checks configured"))
        val failures =
            checks.mapNotNull { check ->
                val result =
                    try {
                        check.run()
                    } catch (t: Throwable) {
                        CheckResult.Fail("check errored (${t::class.java.simpleName})")
                    }
                (result as? CheckResult.Fail)?.let { "${check.name}: ${it.reason}" }
            }
        return if (failures.isEmpty()) GateDecision.Allowed else GateDecision.Denied(failures)
    }
}
