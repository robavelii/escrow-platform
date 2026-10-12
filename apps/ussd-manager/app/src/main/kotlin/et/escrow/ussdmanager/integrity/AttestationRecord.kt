package et.escrow.ussdmanager.integrity

enum class SecurityLevel { SOFTWARE, TRUSTED_ENVIRONMENT, STRONGBOX, UNKNOWN }

enum class VerifiedBootState { VERIFIED, SELF_SIGNED, UNVERIFIED, FAILED, UNKNOWN }

data class RootOfTrust(
    val deviceLocked: Boolean,
    val verifiedBootState: VerifiedBootState,
)

/** The fields of the Android Key Attestation `KeyDescription` that the integrity gate relies on. */
class AttestationRecord(
    val attestationVersion: Int,
    val attestationSecurityLevel: SecurityLevel,
    val attestationChallenge: ByteArray,
    val softwareEnforcedRootOfTrust: RootOfTrust?,
    val hardwareEnforcedRootOfTrust: RootOfTrust?,
)

/**
 * Parses the Android Key Attestation extension (OID [OID]).
 *
 * See https://source.android.com/docs/security/features/keystore/attestation#schema
 */
object AttestationRecordParser {
    const val OID = "1.3.6.1.4.1.11129.2.1.17"
    private const val TAG_ROOT_OF_TRUST = 704L

    /** [extensionValue] is what `X509Certificate.getExtensionValue(OID)` returns: an OCTET STRING wrapping the DER. */
    fun fromExtensionValue(extensionValue: ByteArray): AttestationRecord {
        val wrapper = DerReader(extensionValue).readAll().singleOrNull() ?: throw DerException("expected one OCTET STRING")
        if (!wrapper.isUniversal(DerElement.TAG_OCTET_STRING)) throw DerException("extension value is not an OCTET STRING")
        return parse(wrapper.value)
    }

    fun parse(keyDescription: ByteArray): AttestationRecord {
        val root = DerReader(keyDescription).readAll().singleOrNull() ?: throw DerException("expected one KeyDescription")
        if (!root.isUniversal(DerElement.TAG_SEQUENCE)) throw DerException("KeyDescription is not a SEQUENCE")
        val fields = root.children()
        if (fields.size < 8) throw DerException("KeyDescription has ${fields.size} fields, expected 8")
        val challenge = fields[4]
        if (!challenge.isUniversal(DerElement.TAG_OCTET_STRING)) throw DerException("attestationChallenge is not an OCTET STRING")
        return AttestationRecord(
            attestationVersion = fields[0].asInt(),
            attestationSecurityLevel = securityLevel(fields[1]),
            attestationChallenge = challenge.value,
            softwareEnforcedRootOfTrust = rootOfTrust(fields[6]),
            hardwareEnforcedRootOfTrust = rootOfTrust(fields[7]),
        )
    }

    private fun securityLevel(element: DerElement): SecurityLevel {
        if (!element.isUniversal(DerElement.TAG_ENUMERATED)) throw DerException("securityLevel is not ENUMERATED")
        return when (element.asInt()) {
            0 -> SecurityLevel.SOFTWARE
            1 -> SecurityLevel.TRUSTED_ENVIRONMENT
            2 -> SecurityLevel.STRONGBOX
            else -> SecurityLevel.UNKNOWN
        }
    }

    private fun rootOfTrust(authorizationList: DerElement): RootOfTrust? {
        if (!authorizationList.isUniversal(DerElement.TAG_SEQUENCE)) throw DerException("AuthorizationList is not a SEQUENCE")
        val tagged = authorizationList.children().filter { it.isContextSpecific(TAG_ROOT_OF_TRUST) }
        if (tagged.size > 1) throw DerException("duplicate rootOfTrust")
        val explicit = tagged.singleOrNull() ?: return null
        val sequence = explicit.children().singleOrNull() ?: throw DerException("rootOfTrust is empty")
        if (!sequence.isUniversal(DerElement.TAG_SEQUENCE)) throw DerException("RootOfTrust is not a SEQUENCE")
        val fields = sequence.children()
        if (fields.size < 3) throw DerException("RootOfTrust has ${fields.size} fields, expected at least 3")
        if (!fields[2].isUniversal(DerElement.TAG_ENUMERATED)) throw DerException("verifiedBootState is not ENUMERATED")
        return RootOfTrust(
            deviceLocked = fields[1].asBoolean(),
            verifiedBootState =
                when (fields[2].asInt()) {
                    0 -> VerifiedBootState.VERIFIED
                    1 -> VerifiedBootState.SELF_SIGNED
                    2 -> VerifiedBootState.UNVERIFIED
                    3 -> VerifiedBootState.FAILED
                    else -> VerifiedBootState.UNKNOWN
                },
        )
    }
}
