package et.escrow.ussdmanager.integrity.checks

import et.escrow.ussdmanager.integrity.CheckResult
import et.escrow.ussdmanager.integrity.DerBuilder
import et.escrow.ussdmanager.integrity.DerException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class KeyAttestationCheckTest {
    /** Echoes the challenge it is given into an attestation built by [build]. */
    private fun checkWith(build: (ByteArray) -> ByteArray) = KeyAttestationCheck(AttestationSource { challenge -> build(challenge) })

    @Test
    fun `passes for a locked, verified, hardware-backed device`() {
        assertEquals(CheckResult.Pass, checkWith { DerBuilder.extension(challenge = it) }.run())
    }

    @Test
    fun `passes for StrongBox`() {
        assertEquals(CheckResult.Pass, checkWith { DerBuilder.extension(securityLevel = 2, challenge = it) }.run())
    }

    @Test
    fun `fails when the bootloader is unlocked`() {
        val result = checkWith { DerBuilder.extension(challenge = it, hardwareRootOfTrust = DerBuilder.rootOfTrust(false, 0)) }.run()
        assertEquals(CheckResult.Fail("bootloader is unlocked"), result)
    }

    @Test
    fun `fails when verified boot did not pass`() {
        for ((state, name) in listOf(1 to "SELF_SIGNED", 2 to "UNVERIFIED", 3 to "FAILED")) {
            val result = checkWith { DerBuilder.extension(challenge = it, hardwareRootOfTrust = DerBuilder.rootOfTrust(true, state)) }.run()
            assertEquals(CheckResult.Fail("verified boot state is $name"), result)
        }
    }

    @Test
    fun `fails for software-only attestation`() {
        val result = checkWith { DerBuilder.extension(securityLevel = 0, challenge = it) }.run()
        assertEquals(CheckResult.Fail("attestation is not hardware-backed (SOFTWARE)"), result)
    }

    @Test
    fun `fails when the root of trust is only software-enforced`() {
        val result =
            checkWith {
                DerBuilder.extension(
                    challenge = it,
                    hardwareRootOfTrust = null,
                    softwareAuthorizations = DerBuilder.rootOfTrust(true, 0),
                )
            }.run()
        assertEquals(CheckResult.Fail("no hardware root of trust"), result)
    }

    @Test
    fun `fails on a replayed attestation with a different challenge`() {
        val result = checkWith { DerBuilder.extension(challenge = ByteArray(32) { 42 }) }.run()
        assertEquals(CheckResult.Fail("attestation challenge mismatch"), result)
    }

    @Test
    fun `malformed attestation throws so the gate denies`() {
        assertFailsWith<DerException> { checkWith { byteArrayOf(1, 2, 3) }.run() }
    }
}
