package et.escrow.devices

import org.junit.jupiter.api.Test
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.time.Instant
import java.time.YearMonth
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AttestationVerifierTest {
    private val pki = TestAttestation()
    private val roots = TrustedRoots(pki.rootPem())
    private val policy = AttestationPolicy("et.escrow.ussdmanager", setOf(TestAttestation.SIGNING_DIGEST), 202601)
    private val nonce = Random.nextBytes(32)
    private val now = Instant.now()

    private fun verifier(revoked: () -> Set<String> = { emptySet() }) = AttestationVerifier(roots, RevocationStatus(revoked))

    private fun options() = TestAttestation.Options(challenge = nonce)

    private fun failure(
        chain: List<X509Certificate>,
        policy: AttestationPolicy = this.policy,
        verifier: AttestationVerifier = verifier(),
    ): AttestationFailure = assertFailsWith<AttestationException> { verifier.verify(chain, nonce, policy, now) }.failure

    @Test
    fun `a locked, verified, current, hardware-backed attestation of our app passes`() {
        val leafKeys = TestAttestation.ecKeys()
        val result = verifier().verify(pki.chain(options().copy(leaf = leafKeys)), nonce, policy, now)
        assertEquals(leafKeys.public, result.publicKey)
        assertEquals(SecurityLevel.TRUSTED_ENVIRONMENT, result.securityLevel)
        assertEquals(202609, result.osPatchLevel)
        assertEquals(TestAttestation.BOOT_KEY.toHex(), result.verifiedBootKey)
        val strongbox = verifier().verify(pki.chain(options().copy(attestationLevel = 2, keyMintLevel = 2)), nonce, policy, now)
        assertEquals(SecurityLevel.STRONGBOX, strongbox.securityLevel)
    }

    @Test
    fun `every failed check refuses the attestation with its own reason`() {
        val cases =
            mapOf(
                options().copy(deviceLocked = false) to AttestationFailure.BOOTLOADER_UNLOCKED,
                options().copy(bootState = 1) to AttestationFailure.BOOT_NOT_VERIFIED,
                options().copy(bootState = 2) to AttestationFailure.BOOT_NOT_VERIFIED,
                options().copy(rootOfTrustInHardware = false) to AttestationFailure.NO_ROOT_OF_TRUST,
                options().copy(attestationLevel = 0) to AttestationFailure.SOFTWARE_SECURITY,
                options().copy(keyMintLevel = 0) to AttestationFailure.SOFTWARE_SECURITY,
                options().copy(challenge = Random.nextBytes(32)) to AttestationFailure.CHALLENGE_MISMATCH,
                options().copy(patchLevel = 202512) to AttestationFailure.PATCH_LEVEL_TOO_OLD,
                options().copy(patchLevel = null) to AttestationFailure.PATCH_LEVEL_TOO_OLD,
                options().copy(packages = listOf("com.example.other")) to AttestationFailure.WRONG_APP,
                options().copy(digests = listOf("cd".repeat(32))) to AttestationFailure.WRONG_SIGNER,
                options().copy(digests = listOf(TestAttestation.SIGNING_DIGEST, "cd".repeat(32))) to AttestationFailure.WRONG_SIGNER,
                options().copy(digests = emptyList()) to AttestationFailure.WRONG_SIGNER,
                options().copy(extension = false) to AttestationFailure.NO_ATTESTATION,
                options().copy(rawExtension = byteArrayOf(4, 3, 1, 2, 3)) to AttestationFailure.MALFORMED,
                options().copy(intermediateExpired = true) to AttestationFailure.CERTIFICATE_EXPIRED,
                options().copy(signedByIntermediate = false) to AttestationFailure.CHAIN_BROKEN,
            )
        for ((option, expected) in cases) assertEquals(expected, failure(pki.chain(option)), expected.name)
    }

    @Test
    fun `a chain that does not end at a trusted root is refused`() {
        val other = TestAttestation()
        assertEquals(AttestationFailure.UNTRUSTED_ROOT, failure(other.chain(TestAttestation.Options(challenge = nonce))))
        assertEquals(AttestationFailure.UNTRUSTED_ROOT, failure(pki.chain(options()).dropLast(1)), "the root itself must be present")
        assertEquals(AttestationFailure.MALFORMED, failure(emptyList()))
        assertEquals(AttestationFailure.CHAIN_TOO_LONG, failure(List(11) { pki.rootCert }))
    }

    @Test
    fun `a revoked certificate anywhere in the chain is refused, and so is a missing revocation list`() {
        val chain = pki.chain(options().copy(intermediateSerial = java.math.BigInteger("00ab12cd", 16)))
        assertEquals(AttestationFailure.REVOKED, failure(chain, verifier = verifier { setOf("ab12cd") }))
        assertEquals(AttestationFailure.REVOCATION_UNAVAILABLE, failure(chain, verifier = verifier { error("offline") }))
        verifier { setOf("ffff") }.verify(chain, nonce, policy, now)
        assertEquals("ab12cd", AttestationVerifier.normalizeSerial("00AB12CD"))
    }

    @Test
    fun `an unconfigured policy refuses everything`() {
        assertEquals(AttestationFailure.POLICY_NOT_CONFIGURED, failure(pki.chain(options()), policy.copy(signingDigests = emptySet())))
        assertEquals(AttestationFailure.POLICY_NOT_CONFIGURED, failure(pki.chain(options()), policy.copy(packageName = "")))
    }

    @Test
    fun `the minimum patch level can be relative to today`() {
        assertEquals(202510, AttestationVerifier.minimumPatchLevel(Instant.parse("2026-10-13T00:00:00Z"), 12))
        assertEquals(202604, AttestationVerifier.minimumPatchLevel(Instant.parse("2026-10-13T00:00:00Z"), 6))
        assertEquals(202609, AttestationPolicy.patchLevel(YearMonth.of(2026, 9)))
    }

    @Test
    fun `unreadable certificates are malformed`() {
        val error = assertFailsWith<AttestationException> { AttestationVerifier.parseChain(listOf(byteArrayOf(1, 2, 3))) }
        assertEquals(AttestationFailure.MALFORMED, error.failure)
    }

    @Test
    fun `the bundled Google roots load and are exactly the published ones`() {
        val pem = javaClass.getResource("/attestation/google-roots.pem")!!.readText()
        val google = TrustedRoots(pem)
        assertEquals(2, google.size)
        val fingerprints =
            CertificateFactory
                .getInstance("X.509")
                .generateCertificates(pem.byteInputStream())
                .map { MessageDigest.getInstance("SHA-256").digest(it.encoded).toHex() }
                .toSet()
        assertEquals(
            setOf(
                "cedb1cb6dc896ae5ec797348bce9286753c2b38ee71ce0fbe34a9a1248800dfc",
                "6d9db4ce6c5c0b293166d08986e05774a8776ceb525d9e4329520de12ba4bcc0",
            ),
            fingerprints,
        )
        assertFalse(google.trusts(pki.rootCert.publicKey))
        assertTrue(roots.trusts(pki.rootCert.publicKey))
    }
}
