package et.escrow.ussdmanager.integrity

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class IntegrityGateTest {
    private fun check(
        name: String,
        run: () -> CheckResult,
    ) = object : IntegrityCheck {
        override val name = name

        override fun run() = run()
    }

    @Test
    fun `allows only when every check passes`() {
        val gate = IntegrityGate(listOf(check("a") { CheckResult.Pass }, check("b") { CheckResult.Pass }))
        assertEquals(GateDecision.Allowed, gate.evaluate())
    }

    @Test
    fun `denies when any check fails and reports every failure`() {
        val gate =
            IntegrityGate(
                listOf(
                    check("a") { CheckResult.Pass },
                    check("b") { CheckResult.Fail("bad") },
                    check("c") { CheckResult.Fail("worse") },
                ),
            )
        assertEquals(GateDecision.Denied(listOf("b: bad", "c: worse")), gate.evaluate())
    }

    @Test
    fun `a check that throws denies access`() {
        val gate = IntegrityGate(listOf(check("a") { CheckResult.Pass }, check("boom") { throw IllegalStateException("x") }))
        val decision = assertIs<GateDecision.Denied>(gate.evaluate())
        assertEquals(listOf("boom: check errored (IllegalStateException)"), decision.failures)
    }

    @Test
    fun `an error such as out-of-memory still denies access`() {
        val gate = IntegrityGate(listOf(check("oom") { throw OutOfMemoryError() }))
        assertIs<GateDecision.Denied>(gate.evaluate())
    }

    @Test
    fun `a gate with no checks denies access`() {
        assertIs<GateDecision.Denied>(IntegrityGate(emptyList()).evaluate())
    }
}
