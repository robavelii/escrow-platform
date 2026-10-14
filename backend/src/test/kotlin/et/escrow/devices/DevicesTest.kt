package et.escrow.devices

import et.escrow.TestcontainersConfiguration
import et.escrow.ops.Approvals
import et.escrow.ops.IllegalApprovalException
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.security.KeyPair
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@SpringBootTest(
    properties = [
        "audit.anchors.enabled=false",
        "ledger.snapshots.enabled=false",
        "escrow.timers.enabled=false",
        "payments.payouts.enabled=false",
        "payments.resolver.enabled=false",
        "payments.inbox.enabled=false",
        "payments.deposit-claims.enabled=false",
        "devices.attestation.status-refresh.enabled=false",
        "devices.attestation.signing-cert-sha256=ABABABABABABABABABABABABABABABABABABABABABABABABABABABABABABABAB",
        "devices.attestation.min-os-patch-level=2026-01",
    ],
)
@Import(TestcontainersConfiguration::class, DevicesTest.TestPki::class)
class DevicesTest
    @Autowired
    constructor(
        private val devices: Devices,
        private val codes: EnrolmentCodes,
        private val approvals: Approvals,
        private val jdbc: JdbcClient,
        private val tx: TransactionTemplate,
    ) {
        /** Trusts the test root instead of Google's, with a revocation list the tests control. */
        @TestConfiguration(proxyBeanMethods = false)
        class TestPki {
            @Bean
            @Primary
            fun testRoots() = TrustedRoots(PKI.rootPem())

            @Bean
            @Primary
            fun testRevocations() = RevocationStatus { if (revocationListAvailable) emptySet() else error("status list unreachable") }
        }

        companion object {
            val PKI = TestAttestation()

            @Volatile var revocationListAvailable = true
        }

        private val maker = "user:operator-maker"
        private val checker = "user:operator-checker"

        /** A fresh one-time code, from its own operator so no operator reaches the open-code limit. */
        private fun code() = codes.issue("user:operator-${UUID.randomUUID()}").code

        private data class Enrolled(
            val id: UUID,
            val keys: KeyPair,
            val ticket: IntegrityTicket,
        )

        private fun enrol(): Enrolled {
            val challenge = devices.enrolmentChallenge()
            val keys = TestAttestation.ecKeys()
            val outcome =
                devices.enrol(
                    challenge.id,
                    PKI.encoded(TestAttestation.Options(challenge.nonce, leaf = keys)),
                    "Pixel test",
                    code(),
                )
            val passed = assertIs<AttestationOutcome.Passed>(outcome)
            return Enrolled(passed.deviceId, keys, passed.ticket)
        }

        /** Re-attests the way the app will: a fresh attested key for the new challenge, the request signed by the device key. */
        private fun attest(
            device: Enrolled,
            options: (ByteArray) -> TestAttestation.Options = { TestAttestation.Options(it) },
            signWith: KeyPair = device.keys,
        ): AttestationOutcome {
            val challenge = devices.attestationChallenge(device.id)
            return devices.attest(
                device.id,
                challenge.id,
                PKI.encoded(options(challenge.nonce)),
                TestAttestation.sign(signWith.private, challenge.nonce),
            )
        }

        private fun status(id: UUID) = devices.find(id)!!.status

        private fun requestRelease(id: UUID) =
            approvals.request("RELEASE_DEVICE", mapOf("deviceId" to id.toString()), "screen checked", maker)

        private fun assertRejected(
            expected: String,
            block: () -> Unit,
        ) {
            val error = assertFails { tx.executeWithoutResult { block() } }
            assertContains(generateSequence(error) { it.cause }.mapNotNull { it.message }.joinToString(" | "), expected)
        }

        @Test
        fun `a device that passes attestation is enrolled with a 15-minute ticket`() {
            val device = enrol()
            assertEquals(DeviceStatus.ACTIVE, status(device.id))
            assertEquals(
                device.keys.public.encoded
                    .toList(),
                devices.find(device.id)!!.publicKey.toList(),
                "the attested key is the device key",
            )
            val now = Instant.now()
            assertTrue(devices.validTicket(device.id, device.ticket.token, now))
            assertTrue(devices.validTicket(device.id, device.ticket.token, now.plus(Duration.ofMinutes(14))))
            assertFalse(devices.validTicket(device.id, device.ticket.token, now.plus(Duration.ofMinutes(16))))
            assertFalse(devices.validTicket(device.id, "forged", now))
            assertFalse(device.ticket.token in device.ticket.toString(), "the token never appears in logs")
        }

        @Test
        fun `a challenge works once, only before it expires, and only for its purpose`() {
            val challenge = devices.enrolmentChallenge()
            val chain = PKI.encoded(TestAttestation.Options(challenge.nonce))
            assertIs<AttestationOutcome.Passed>(devices.enrol(challenge.id, chain, "first", code()))
            assertEquals(AttestationOutcome.Refused(RequestFailure.CHALLENGE_USED), devices.enrol(challenge.id, chain, "replay", code()))

            val late = devices.enrolmentChallenge()
            assertEquals(
                AttestationOutcome.Refused(RequestFailure.CHALLENGE_EXPIRED),
                devices.enrol(
                    late.id,
                    PKI.encoded(TestAttestation.Options(late.nonce)),
                    "late",
                    code(),
                    Instant.now().plus(Duration.ofMinutes(6)),
                ),
            )
            assertEquals(AttestationOutcome.Refused(RequestFailure.CHALLENGE_UNKNOWN), devices.enrol(UUID.randomUUID(), chain, "x", code()))

            val a = enrol()
            val b = enrol()
            val forA = devices.attestationChallenge(a.id)
            val outcome =
                devices.attest(
                    b.id,
                    forA.id,
                    PKI.encoded(TestAttestation.Options(forA.nonce)),
                    TestAttestation.sign(b.keys.private, forA.nonce),
                )
            assertEquals(AttestationOutcome.Refused(RequestFailure.CHALLENGE_NOT_FOR_THIS_DEVICE), outcome)
        }

        @Test
        fun `a failing enrolment creates no device and is recorded`() {
            val challenge = devices.enrolmentChallenge()
            val outcome =
                devices.enrol(
                    challenge.id,
                    PKI.encoded(TestAttestation.Options(challenge.nonce, deviceLocked = false)),
                    "unlocked",
                    code(),
                )
            assertEquals(AttestationOutcome.Failed(AttestationFailure.BOOTLOADER_UNLOCKED), outcome)
            val recorded =
                jdbc
                    .sql("SELECT outcome, failure, device_id FROM device_attestations WHERE challenge_id = :c")
                    .param("c", challenge.id)
                    .query { rs, _ -> Triple(rs.getString(1), rs.getString(2), rs.getObject(3)) }
                    .single()
            assertEquals(Triple("FAILED", "BOOTLOADER_UNLOCKED", null), recorded)
        }

        @Test
        fun `without a recent revocation list nothing is enrolled`() {
            revocationListAvailable = false
            try {
                val challenge = devices.enrolmentChallenge()
                val outcome = devices.enrol(challenge.id, PKI.encoded(TestAttestation.Options(challenge.nonce)), "offline", code())
                assertEquals(AttestationOutcome.Failed(AttestationFailure.REVOCATION_UNAVAILABLE), outcome)
            } finally {
                revocationListAvailable = true
            }
        }

        @Test
        fun `a signed, passing re-attestation issues a fresh ticket`() {
            val device = enrol()
            val passed = assertIs<AttestationOutcome.Passed>(attest(device))
            assertTrue(devices.validTicket(device.id, passed.ticket.token))
            assertTrue(devices.validTicket(device.id, device.ticket.token), "earlier tickets run until they expire")
        }

        @Test
        fun `an unsigned request judges nothing, so nobody else can quarantine a device`() {
            val device = enrol()
            val outcome = attest(device, { TestAttestation.Options(it, deviceLocked = false) }, signWith = TestAttestation.ecKeys())
            assertEquals(AttestationOutcome.Refused(RequestFailure.SIGNATURE_INVALID), outcome)
            assertEquals(DeviceStatus.ACTIVE, status(device.id))
        }

        @Test
        fun `a failing re-attestation quarantines the device and invalidates its tickets`() {
            val device = enrol()
            assertEquals(
                AttestationOutcome.Failed(AttestationFailure.PATCH_LEVEL_TOO_OLD),
                attest(device, {
                    TestAttestation.Options(it, patchLevel = 202501)
                }),
            )
            val quarantined = devices.find(device.id)!!
            assertEquals(DeviceStatus.QUARANTINED, quarantined.status)
            assertEquals("attestation failed: PATCH_LEVEL_TOO_OLD", quarantined.quarantineReason)
            assertFalse(devices.validTicket(device.id, device.ticket.token))

            val other = enrol()
            assertEquals(
                AttestationOutcome.Failed(AttestationFailure.DIFFERENT_DEVICE),
                attest(other, { TestAttestation.Options(it, bootKey = ByteArray(32) { 9 }) }),
                "an attestation from another phone, signed with a stolen device key",
            )
            assertEquals(DeviceStatus.QUARANTINED, status(other.id))
        }

        @Test
        fun `leaving quarantine takes a second operator and a fresh passing attestation, once`() {
            val device = enrol()
            devices.quarantine(device.id, "DEVICE_INTEGRITY_FAILED reported by the app", "device:${device.id}")
            assertEquals(AttestationOutcome.StillQuarantined(device.id), attest(device), "passing alone does not release it")

            val request = requestRelease(device.id)
            assertFailsWith<IllegalApprovalException> { approvals.approve(request.id, maker) }
            approvals.approve(request.id, checker)
            assertEquals(DeviceStatus.QUARANTINED, status(device.id), "still quarantined until it attests again")
            assertIs<AttestationOutcome.Failed>(attest(device, { TestAttestation.Options(it, bootState = 2) }))
            assertEquals(DeviceStatus.QUARANTINED, status(device.id), "a failing attestation does not use the release")

            val passed = assertIs<AttestationOutcome.Passed>(attest(device))
            assertEquals(DeviceStatus.ACTIVE, status(device.id))
            assertTrue(devices.validTicket(device.id, passed.ticket.token))

            devices.quarantine(device.id, "again", "user:operator-maker")
            assertEquals(AttestationOutcome.StillQuarantined(device.id), attest(device), "a release works once")
        }

        @Test
        fun `the database enforces quarantine, single-use challenges and short tickets`() {
            val device = enrol()
            devices.quarantine(device.id, "test", "user:operator-maker")
            assertRejected("only with an unused approved RELEASE_DEVICE request") {
                jdbc
                    .sql("UPDATE devices SET status = 'ACTIVE', quarantine_reason = NULL, version = version + 1 WHERE id = :id")
                    .param("id", device.id)
                    .update()
            }
            assertRejected("immutable") {
                jdbc.sql("UPDATE devices SET public_key = '\\x00', version = version + 1 WHERE id = :id").param("id", device.id).update()
            }
            assertRejected("never deleted") { jdbc.sql("DELETE FROM devices WHERE id = :id").param("id", device.id).update() }

            val challenge = devices.enrolmentChallenge()
            devices.enrol(challenge.id, PKI.encoded(TestAttestation.Options(challenge.nonce)), "x", code())
            assertRejected("can only be used, once") {
                jdbc.sql("UPDATE device_challenges SET used_at = now() WHERE id = :id").param("id", challenge.id).update()
            }
            assertRejected("device_attestations_challenge_id_key") {
                jdbc
                    .sql("INSERT INTO device_attestations (id, challenge_id, outcome) VALUES (:id, :c, 'PASSED')")
                    .param("id", UUID.randomUUID())
                    .param("c", challenge.id)
                    .update()
            }
            assertRejected("integrity_tickets_at_most_15_minutes") {
                jdbc
                    .sql(
                        """
                        INSERT INTO integrity_tickets (id, device_id, attestation_id, token_hash, expires_at)
                        SELECT :id, device_id, id, repeat('0', 64), now() + interval '16 minutes'
                        FROM device_attestations WHERE challenge_id = :c
                        """.trimIndent(),
                    ).param("id", UUID.randomUUID())
                    .param("c", challenge.id)
                    .update()
            }
            assertRejected("append-only") { jdbc.sql("UPDATE integrity_tickets SET expires_at = now() + interval '1 day'").update() }
            assertNull(devices.find(UUID.randomUUID()))
        }
    }
