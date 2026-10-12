package et.escrow.ussdmanager.integrity.checks

import et.escrow.ussdmanager.integrity.CheckResult
import et.escrow.ussdmanager.integrity.IntegrityCheck
import java.security.MessageDigest

/** Denies unless the APK is signed by exactly one certificate whose SHA-256 matches the pinned digest. */
class SigningCertificateCheck(
    private val expectedSha256Hex: String,
    private val signingCertificates: () -> List<ByteArray>,
) : IntegrityCheck {
    override val name = "signing-certificate"

    override fun run(): CheckResult {
        val expected = expectedSha256Hex.trim().lowercase()
        if (!expected.matches(Regex("^[0-9a-f]{64}$"))) return CheckResult.Fail("no pinned signing certificate in this build")
        val certificate = signingCertificates().singleOrNull() ?: return CheckResult.Fail("expected exactly one signer")
        val actual = MessageDigest.getInstance("SHA-256").digest(certificate).joinToString("") { "%02x".format(it) }
        return if (MessageDigest.isEqual(actual.toByteArray(), expected.toByteArray())) {
            CheckResult.Pass
        } else {
            CheckResult.Fail("APK signing certificate does not match")
        }
    }
}
