package et.escrow.ussdmanager.integrity.checks

import et.escrow.ussdmanager.integrity.AttestationRecord
import et.escrow.ussdmanager.integrity.AttestationRecordParser
import et.escrow.ussdmanager.integrity.CheckResult
import et.escrow.ussdmanager.integrity.IntegrityCheck
import et.escrow.ussdmanager.integrity.SecurityLevel
import et.escrow.ussdmanager.integrity.VerifiedBootState
import java.security.MessageDigest
import java.security.SecureRandom

/** Produces the Key Attestation extension value for a fresh hardware key bound to [challenge]. */
fun interface AttestationSource {
    fun attest(challenge: ByteArray): ByteArray
}

/**
 * Proves, from a hardware-signed attestation, that the bootloader is locked and verified boot passed.
 * Unlike system properties, this cannot be spoofed by a rooted userspace.
 */
class KeyAttestationCheck(
    private val source: AttestationSource,
    private val random: SecureRandom = SecureRandom(),
) : IntegrityCheck {
    override val name = "key-attestation"

    override fun run(): CheckResult {
        val challenge = ByteArray(32).also(random::nextBytes)
        val record = AttestationRecordParser.fromExtensionValue(source.attest(challenge))
        return evaluate(record, challenge)
    }

    companion object {
        fun evaluate(
            record: AttestationRecord,
            expectedChallenge: ByteArray,
        ): CheckResult {
            if (record.attestationSecurityLevel != SecurityLevel.TRUSTED_ENVIRONMENT &&
                record.attestationSecurityLevel != SecurityLevel.STRONGBOX
            ) {
                return CheckResult.Fail("attestation is not hardware-backed (${record.attestationSecurityLevel})")
            }
            if (!MessageDigest.isEqual(record.attestationChallenge, expectedChallenge)) {
                return CheckResult.Fail("attestation challenge mismatch")
            }
            val rootOfTrust = record.hardwareEnforcedRootOfTrust ?: return CheckResult.Fail("no hardware root of trust")
            if (!rootOfTrust.deviceLocked) return CheckResult.Fail("bootloader is unlocked")
            if (rootOfTrust.verifiedBootState != VerifiedBootState.VERIFIED) {
                return CheckResult.Fail("verified boot state is ${rootOfTrust.verifiedBootState}")
            }
            return CheckResult.Pass
        }
    }
}
