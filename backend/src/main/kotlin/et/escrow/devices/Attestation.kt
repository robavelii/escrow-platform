package et.escrow.devices

import org.bouncycastle.asn1.ASN1Boolean
import org.bouncycastle.asn1.ASN1Encodable
import org.bouncycastle.asn1.ASN1Enumerated
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.ASN1OctetString
import org.bouncycastle.asn1.ASN1Primitive
import org.bouncycastle.asn1.ASN1Sequence
import org.bouncycastle.asn1.ASN1Set
import org.bouncycastle.asn1.ASN1TaggedObject
import java.math.BigInteger
import java.security.MessageDigest
import java.security.PublicKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneOffset
import java.util.Date

/** Why an attestation was refused. Every unexpected condition maps to one of these: there is no "allow on error". */
enum class AttestationFailure {
    POLICY_NOT_CONFIGURED,
    MALFORMED,
    CHAIN_TOO_LONG,
    CHAIN_BROKEN,
    CERTIFICATE_EXPIRED,
    UNTRUSTED_ROOT,
    REVOCATION_UNAVAILABLE,
    REVOKED,
    NO_ATTESTATION,
    SOFTWARE_SECURITY,
    CHALLENGE_MISMATCH,
    NO_ROOT_OF_TRUST,
    BOOTLOADER_UNLOCKED,
    BOOT_NOT_VERIFIED,
    PATCH_LEVEL_TOO_OLD,
    WRONG_APP,
    WRONG_SIGNER,
    DIFFERENT_DEVICE,
}

class AttestationException(
    val failure: AttestationFailure,
    detail: String,
) : RuntimeException("$failure: $detail")

enum class SecurityLevel { SOFTWARE, TRUSTED_ENVIRONMENT, STRONGBOX }

/** What the backend requires of an attestation from the USSD Manager. */
data class AttestationPolicy(
    val packageName: String,
    /** SHA-256 digests (lowercase hex) of the certificates allowed to sign the app. */
    val signingDigests: Set<String>,
    /** Oldest acceptable OS security patch, as Android reports it: YYYYMM. */
    val minOsPatchLevel: Int,
) {
    val configured: Boolean get() = packageName.isNotBlank() && signingDigests.isNotEmpty() && minOsPatchLevel > 0

    companion object {
        fun patchLevel(month: YearMonth) = month.year * 100 + month.monthValue
    }
}

/** The facts an accepted attestation established. */
data class VerifiedAttestation(
    /** The attested key: at enrolment it becomes the device key. */
    val publicKey: PublicKey,
    val securityLevel: SecurityLevel,
    val osPatchLevel: Int,
    /** Hex of the verified boot key: identifies the device's boot chain across attestations. */
    val verifiedBootKey: String,
)

/** Google's hardware attestation roots (or, in tests, a test root). Only their public keys matter. */
class TrustedRoots(
    pem: String,
) {
    private val keys: List<ByteArray> =
        CertificateFactory
            .getInstance("X.509")
            .generateCertificates(pem.byteInputStream())
            .map { (it as X509Certificate).publicKey.encoded }
            .also { require(it.isNotEmpty()) { "no trusted attestation roots" } }

    val size: Int get() = keys.size

    fun trusts(key: PublicKey) = keys.any { MessageDigest.isEqual(it, key.encoded) }
}

/** Google's attestation status list: serial numbers (lowercase hex) of revoked or suspended certificates. */
fun interface RevocationStatus {
    /** Throws when no sufficiently recent list is available: the verifier then refuses (fails closed). */
    fun revokedSerials(): Set<String>
}

/**
 * Verifies an Android Key Attestation certificate chain (leaf first), per
 * https://developer.android.com/privacy-and-security/security-key-attestation:
 * signatures up the chain to a trusted Google root, validity, the revocation list, then the KeyDescription extension of
 * the leaf: hardware security level, our challenge, a locked bootloader with a verified boot, a recent OS patch, and
 * our app's package name and signing certificate.
 */
class AttestationVerifier(
    private val roots: TrustedRoots,
    private val revocations: RevocationStatus,
) {
    fun verify(
        chain: List<X509Certificate>,
        challenge: ByteArray,
        policy: AttestationPolicy,
        now: Instant,
    ): VerifiedAttestation {
        if (!policy.configured) fail(AttestationFailure.POLICY_NOT_CONFIGURED, "package, signing digests and patch level are required")
        if (chain.isEmpty()) fail(AttestationFailure.MALFORMED, "empty chain")
        if (chain.size > MAX_CHAIN) fail(AttestationFailure.CHAIN_TOO_LONG, "${chain.size} certificates")

        for (i in 0 until chain.size - 1) {
            try {
                chain[i].verify(chain[i + 1].publicKey)
            } catch (e: Exception) {
                fail(AttestationFailure.CHAIN_BROKEN, "certificate $i is not signed by certificate ${i + 1}")
            }
        }
        // The leaf's validity reflects the key's own parameters, not the issuer's; every issuer must be valid now.
        for (cert in chain.drop(1)) {
            try {
                cert.checkValidity(Date.from(now))
            } catch (e: Exception) {
                fail(AttestationFailure.CERTIFICATE_EXPIRED, "certificate ${cert.serialNumber.toString(16)} is not valid now")
            }
        }
        if (!roots.trusts(chain.last().publicKey)) fail(AttestationFailure.UNTRUSTED_ROOT, "the chain does not end at a trusted root")

        val revoked =
            try {
                revocations.revokedSerials()
            } catch (e: Exception) {
                fail(AttestationFailure.REVOCATION_UNAVAILABLE, "no recent revocation list")
            }
        chain.firstOrNull { serial(it.serialNumber) in revoked }?.let {
            fail(AttestationFailure.REVOKED, "certificate ${serial(it.serialNumber)} is revoked")
        }

        val description = KeyDescription.of(chain.first())
        if (description.attestationSecurityLevel == SecurityLevel.SOFTWARE || description.keyMintSecurityLevel == SecurityLevel.SOFTWARE) {
            fail(AttestationFailure.SOFTWARE_SECURITY, "the key is not hardware-backed")
        }
        if (!MessageDigest.isEqual(
                description.challenge,
                challenge,
            )
        ) {
            fail(AttestationFailure.CHALLENGE_MISMATCH, "the challenge is not ours")
        }

        val rootOfTrust = description.hardwareEnforced.rootOfTrust ?: fail(AttestationFailure.NO_ROOT_OF_TRUST, "no hardware root of trust")
        if (!rootOfTrust.deviceLocked) fail(AttestationFailure.BOOTLOADER_UNLOCKED, "the bootloader is unlocked")
        if (rootOfTrust.verifiedBootState !=
            VERIFIED
        ) {
            fail(AttestationFailure.BOOT_NOT_VERIFIED, "verified boot state ${rootOfTrust.verifiedBootState}")
        }

        val patch = description.hardwareEnforced.osPatchLevel ?: fail(AttestationFailure.PATCH_LEVEL_TOO_OLD, "no OS patch level")
        if (patch <
            policy.minOsPatchLevel
        ) {
            fail(AttestationFailure.PATCH_LEVEL_TOO_OLD, "patch $patch is older than ${policy.minOsPatchLevel}")
        }

        val application =
            description.softwareEnforced.applicationId ?: description.hardwareEnforced.applicationId
                ?: fail(AttestationFailure.WRONG_APP, "no attestation application id")
        if (policy.packageName !in application.packages) fail(AttestationFailure.WRONG_APP, "not attested for ${policy.packageName}")
        if (application.signatureDigests.isEmpty() || !policy.signingDigests.containsAll(application.signatureDigests)) {
            fail(AttestationFailure.WRONG_SIGNER, "the app is signed by an unexpected certificate")
        }

        return VerifiedAttestation(
            publicKey = chain.first().publicKey,
            securityLevel = description.attestationSecurityLevel,
            osPatchLevel = patch,
            verifiedBootKey = rootOfTrust.verifiedBootKey.toHex(),
        )
    }

    companion object {
        const val MAX_CHAIN = 10
        private const val VERIFIED = 0

        /** Serial numbers as the status list writes them: lowercase hex without leading zeros. */
        fun serial(number: BigInteger): String = number.toString(16)

        fun normalizeSerial(text: String): String = text.lowercase().trimStart('0').ifEmpty { "0" }

        fun parseChain(encoded: List<ByteArray>): List<X509Certificate> {
            val factory = CertificateFactory.getInstance("X.509")
            return try {
                encoded.map { factory.generateCertificate(it.inputStream()) as X509Certificate }
            } catch (e: Exception) {
                fail(AttestationFailure.MALFORMED, "a certificate could not be read")
            }
        }

        /** The month a patch level must not be older than, given a maximum age in months. */
        fun minimumPatchLevel(
            now: Instant,
            maxAgeMonths: Long,
        ): Int = AttestationPolicy.patchLevel(YearMonth.from(now.atOffset(ZoneOffset.UTC)).minusMonths(maxAgeMonths))

        internal fun fail(
            failure: AttestationFailure,
            detail: String,
        ): Nothing = throw AttestationException(failure, detail)
    }
}

internal class RootOfTrust(
    val verifiedBootKey: ByteArray,
    val deviceLocked: Boolean,
    val verifiedBootState: Int,
)

internal class ApplicationId(
    val packages: Set<String>,
    val signatureDigests: Set<String>,
)

internal class AuthorizationList(
    val rootOfTrust: RootOfTrust?,
    val osPatchLevel: Int?,
    val applicationId: ApplicationId?,
)

/**
 * The KeyDescription extension (OID 1.3.6.1.4.1.11129.2.1.17), per
 * https://source.android.com/docs/security/features/keystore/attestation#schema. Only the fields the verifier needs are
 * read; anything malformed or duplicated is refused.
 */
internal class KeyDescription(
    val attestationSecurityLevel: SecurityLevel,
    val keyMintSecurityLevel: SecurityLevel,
    val challenge: ByteArray,
    val softwareEnforced: AuthorizationList,
    val hardwareEnforced: AuthorizationList,
) {
    companion object {
        const val OID = "1.3.6.1.4.1.11129.2.1.17"
        private const val TAG_ROOT_OF_TRUST = 704
        private const val TAG_OS_PATCH_LEVEL = 706
        private const val TAG_APPLICATION_ID = 709

        fun of(leaf: X509Certificate): KeyDescription {
            val extension =
                leaf.getExtensionValue(OID) ?: AttestationVerifier.fail(AttestationFailure.NO_ATTESTATION, "no attestation extension")
            return try {
                parse(ASN1OctetString.getInstance(extension).octets)
            } catch (e: AttestationException) {
                throw e
            } catch (e: Exception) {
                AttestationVerifier.fail(AttestationFailure.MALFORMED, "the attestation extension could not be read")
            }
        }

        private fun parse(der: ByteArray): KeyDescription {
            val fields = ASN1Sequence.getInstance(ASN1Primitive.fromByteArray(der))
            require(fields.size() >= 8) { "KeyDescription has ${fields.size()} fields" }
            return KeyDescription(
                attestationSecurityLevel = securityLevel(fields.getObjectAt(1)),
                keyMintSecurityLevel = securityLevel(fields.getObjectAt(3)),
                challenge = ASN1OctetString.getInstance(fields.getObjectAt(4)).octets,
                softwareEnforced = authorizations(fields.getObjectAt(6)),
                hardwareEnforced = authorizations(fields.getObjectAt(7)),
            )
        }

        private fun securityLevel(value: ASN1Encodable) =
            when (ASN1Enumerated.getInstance(value).intValueExact()) {
                0 -> SecurityLevel.SOFTWARE
                1 -> SecurityLevel.TRUSTED_ENVIRONMENT
                2 -> SecurityLevel.STRONGBOX
                else -> throw IllegalArgumentException("unknown security level")
            }

        private fun authorizations(value: ASN1Encodable): AuthorizationList {
            val tagged = ASN1Sequence.getInstance(value).map { ASN1TaggedObject.getInstance(it) }
            val byTag = tagged.groupBy { it.tagNo }
            require(byTag.values.all { it.size == 1 }) { "duplicate authorization tag" }

            fun explicit(tag: Int) = byTag[tag]?.single()?.explicitBaseObject
            return AuthorizationList(
                rootOfTrust = explicit(TAG_ROOT_OF_TRUST)?.let(::rootOfTrust),
                osPatchLevel = explicit(TAG_OS_PATCH_LEVEL)?.let { ASN1Integer.getInstance(it).intValueExact() },
                applicationId = explicit(TAG_APPLICATION_ID)?.let { applicationId(ASN1OctetString.getInstance(it).octets) },
            )
        }

        private fun rootOfTrust(value: ASN1Encodable): RootOfTrust {
            val fields = ASN1Sequence.getInstance(value)
            require(fields.size() >= 3) { "RootOfTrust has ${fields.size()} fields" }
            return RootOfTrust(
                verifiedBootKey = ASN1OctetString.getInstance(fields.getObjectAt(0)).octets,
                deviceLocked = ASN1Boolean.getInstance(fields.getObjectAt(1)).isTrue,
                verifiedBootState = ASN1Enumerated.getInstance(fields.getObjectAt(2)).intValueExact(),
            )
        }

        private fun applicationId(der: ByteArray): ApplicationId {
            val fields = ASN1Sequence.getInstance(ASN1Primitive.fromByteArray(der))
            require(fields.size() == 2) { "AttestationApplicationId has ${fields.size()} fields" }
            val packages =
                ASN1Set.getInstance(fields.getObjectAt(0)).map { info ->
                    String(ASN1OctetString.getInstance(ASN1Sequence.getInstance(info).getObjectAt(0)).octets, Charsets.UTF_8)
                }
            val digests = ASN1Set.getInstance(fields.getObjectAt(1)).map { ASN1OctetString.getInstance(it).octets.toHex() }
            return ApplicationId(packages.toSet(), digests.toSet())
        }
    }
}

internal fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }
