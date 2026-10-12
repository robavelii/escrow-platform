package et.escrow.ussdmanager.integrity

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class AttestationRecordParserTest {
    private val challenge = ByteArray(32) { 1 }

    @Test
    fun `parses a locked and verified TEE attestation`() {
        val record = AttestationRecordParser.fromExtensionValue(DerBuilder.extension(challenge = challenge))
        assertEquals(SecurityLevel.TRUSTED_ENVIRONMENT, record.attestationSecurityLevel)
        assertContentEquals(challenge, record.attestationChallenge)
        assertEquals(RootOfTrust(deviceLocked = true, verifiedBootState = VerifiedBootState.VERIFIED), record.hardwareEnforcedRootOfTrust)
        assertNull(record.softwareEnforcedRootOfTrust)
    }

    @Test
    fun `parses an unlocked bootloader`() {
        val ext = DerBuilder.extension(challenge = challenge, hardwareRootOfTrust = DerBuilder.rootOfTrust(locked = false, bootState = 2))
        val rot = AttestationRecordParser.fromExtensionValue(ext).hardwareEnforcedRootOfTrust
        assertEquals(RootOfTrust(deviceLocked = false, verifiedBootState = VerifiedBootState.UNVERIFIED), rot)
    }

    @Test
    fun `parses StrongBox and software security levels`() {
        assertEquals(
            SecurityLevel.STRONGBOX,
            AttestationRecordParser
                .fromExtensionValue(
                    DerBuilder.extension(securityLevel = 2, challenge = challenge),
                ).attestationSecurityLevel,
        )
        assertEquals(
            SecurityLevel.SOFTWARE,
            AttestationRecordParser
                .fromExtensionValue(
                    DerBuilder.extension(securityLevel = 0, challenge = challenge),
                ).attestationSecurityLevel,
        )
    }

    @Test
    fun `reports a missing hardware root of trust as null`() {
        val ext = DerBuilder.extension(challenge = challenge, hardwareRootOfTrust = null)
        assertNull(AttestationRecordParser.fromExtensionValue(ext).hardwareEnforcedRootOfTrust)
    }

    @Test
    fun `rejects a duplicated root of trust`() {
        val twice = DerBuilder.concat(DerBuilder.rootOfTrust(true, 0), DerBuilder.rootOfTrust(false, 2))
        val ext = DerBuilder.extension(challenge = challenge, hardwareRootOfTrust = twice)
        assertFailsWith<DerException> { AttestationRecordParser.fromExtensionValue(ext) }
    }

    @Test
    fun `rejects malformed structures`() {
        assertFailsWith<DerException> { AttestationRecordParser.fromExtensionValue(byteArrayOf()) }
        assertFailsWith<DerException> { AttestationRecordParser.fromExtensionValue(DerBuilder.integer(1)) }
        assertFailsWith<DerException> {
            AttestationRecordParser.fromExtensionValue(DerBuilder.octets(DerBuilder.sequence(DerBuilder.integer(1))))
        }
    }
}
