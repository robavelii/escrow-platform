package et.escrow.devices

import et.escrow.audit.AuditTrail
import et.escrow.ops.Approval
import et.escrow.ops.ApprovalHandler
import et.escrow.shared.Ids
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.io.ResourceLoader
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.client.RestClient
import tools.jackson.databind.json.JsonMapper
import java.net.http.HttpClient
import java.security.MessageDigest
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.interfaces.RSAPublicKey
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID

enum class DeviceStatus { ACTIVE, QUARANTINED }

enum class ChallengePurpose { ENROL, ATTEST }

data class Device(
    val id: UUID,
    val label: String,
    val status: DeviceStatus,
    val publicKey: ByteArray,
    val verifiedBootKey: String,
    val quarantineReason: String?,
    val releaseApproval: UUID?,
    val version: Long,
)

/** A single-use nonce for the device to put in its attestation. */
data class DeviceChallenge(
    val id: UUID,
    val nonce: ByteArray,
    val expiresAt: Instant,
)

/** A bearer ticket proving the device passed attestation in the last 15 minutes. Only its hash is stored. */
data class IntegrityTicket(
    val token: String,
    val expiresAt: Instant,
) {
    override fun toString() = "IntegrityTicket(expiresAt=$expiresAt)"
}

/** Why an attestation request was refused before or instead of judging the device. */
enum class RequestFailure {
    CHALLENGE_UNKNOWN,
    CHALLENGE_USED,
    CHALLENGE_EXPIRED,
    CHALLENGE_NOT_FOR_THIS_DEVICE,
    SIGNATURE_INVALID,
    ALREADY_ENROLLED,
    DEVICE_UNKNOWN,

    /** The enrolment code is unknown, expired or already used. */
    ENROLMENT_CODE_INVALID,
}

sealed interface AttestationOutcome {
    /** Passed: the device holds a fresh ticket. */
    data class Passed(
        val deviceId: UUID,
        val ticket: IntegrityTicket,
    ) : AttestationOutcome

    /** The attestation itself failed. For an enrolled device, the device is now QUARANTINED. */
    data class Failed(
        val failure: AttestationFailure,
    ) : AttestationOutcome

    /** The request could not be attributed to a fresh challenge or to the device; the device was not judged. */
    data class Refused(
        val failure: RequestFailure,
    ) : AttestationOutcome

    /** The attestation passed but the device stays quarantined until an operator release is approved. */
    data class StillQuarantined(
        val deviceId: UUID,
    ) : AttestationOutcome
}

/**
 * Device enrolment and remote attestation (DEVICE_GATEWAY_PLAN, boot integrity gate, stage 2).
 *
 * A device asks for a challenge, generates a hardware-backed attestation key with that challenge, and sends the
 * chain. [enrol] accepts a new device whose attestation passes, and its attested key becomes the device key.
 * [attest] re-attests an enrolled device: the request must be signed by the device key over the challenge, the
 * attestation must pass and come from the same boot chain. A pass issues an integrity ticket valid for [ticketTtl]
 * (at most 15 minutes); a failure quarantines the device. Every outcome is committed, including failures, and every
 * challenge is used at most once.
 */
@Service
class Devices(
    private val jdbc: JdbcClient,
    private val ids: Ids,
    private val audit: AuditTrail,
    private val codes: EnrolmentCodes,
    private val verifier: AttestationVerifier,
    private val policy: AttestationPolicySource,
    @param:Value("\${devices.challenge-ttl:PT5M}") private val challengeTtl: Duration,
    @param:Value("\${devices.ticket-ttl:PT15M}") private val ticketTtl: Duration,
) {
    private val random = SecureRandom()

    init {
        require(ticketTtl > Duration.ZERO && ticketTtl <= Duration.ofMinutes(15)) { "an integrity ticket lives at most 15 minutes" }
    }

    @Transactional
    fun enrolmentChallenge(): DeviceChallenge = challenge(ChallengePurpose.ENROL, null)

    @Transactional
    fun attestationChallenge(deviceId: UUID): DeviceChallenge {
        find(deviceId) ?: throw IllegalArgumentException("unknown device $deviceId")
        return challenge(ChallengePurpose.ATTEST, deviceId)
    }

    /**
     * Enrols a new device from an attestation chain (leaf first, DER) made with an enrolment challenge, and an
     * operator's one-time [enrolmentCode]. The code is spent by this attempt whatever its outcome.
     */
    @Transactional
    fun enrol(
        challengeId: UUID,
        chain: List<ByteArray>,
        label: String,
        enrolmentCode: String,
        now: Instant = Instant.now(),
    ): AttestationOutcome {
        val challenge = consume(challengeId, ChallengePurpose.ENROL, null, now)
        if (challenge is Consumed.Refused) return AttestationOutcome.Refused(challenge.failure)
        challenge as Consumed.Fresh
        val code = codes.consume(enrolmentCode) ?: return AttestationOutcome.Refused(RequestFailure.ENROLMENT_CODE_INVALID)
        val verified =
            try {
                verifier.verify(AttestationVerifier.parseChain(chain), challenge.nonce, policy.current(now), now)
            } catch (e: AttestationException) {
                record(null, challengeId, e.failure, null)
                log.warn("device enrolment refused: {}", e.failure)
                return AttestationOutcome.Failed(e.failure)
            }
        val fingerprint = sha256(verified.publicKey.encoded)
        if (findByFingerprint(fingerprint) != null) return AttestationOutcome.Refused(RequestFailure.ALREADY_ENROLLED)
        val deviceId = ids.next()
        jdbc
            .sql(
                """
                INSERT INTO devices (id, label, status, public_key, key_fingerprint, verified_boot_key, last_attested_at)
                VALUES (:id, :label, 'ACTIVE', :key, :fingerprint, :bootKey, now())
                """.trimIndent(),
            ).param("id", deviceId)
            .param("label", label)
            .param("key", verified.publicKey.encoded)
            .param("fingerprint", fingerprint)
            .param("bootKey", verified.verifiedBootKey)
            .update()
        val attestation = record(deviceId, challengeId, null, verified)
        codes.attach(code, deviceId)
        audit.record(
            ENTITY,
            deviceId.toString(),
            "device:$deviceId",
            "ENROLLED",
            after =
                mapOf(
                    "label" to label,
                    "patch" to verified.osPatchLevel,
                    "enrolmentCode" to code.toString(),
                    "codeIssuedBy" to codes.issuedBy(code),
                ),
        )
        return AttestationOutcome.Passed(deviceId, issueTicket(deviceId, attestation))
    }

    /**
     * Re-attests [deviceId]. [signature] is the device key's signature over the challenge nonce: without it the request
     * is refused and nothing is judged, so nobody else can get a device quarantined.
     */
    @Transactional
    fun attest(
        deviceId: UUID,
        challengeId: UUID,
        chain: List<ByteArray>,
        signature: ByteArray,
        now: Instant = Instant.now(),
    ): AttestationOutcome {
        val device = lock(deviceId) ?: return AttestationOutcome.Refused(RequestFailure.DEVICE_UNKNOWN)
        val challenge = consume(challengeId, ChallengePurpose.ATTEST, deviceId, now)
        if (challenge is Consumed.Refused) return AttestationOutcome.Refused(challenge.failure)
        challenge as Consumed.Fresh
        if (!verifySignature(device, challenge.nonce, signature)) return AttestationOutcome.Refused(RequestFailure.SIGNATURE_INVALID)

        val verified =
            try {
                verifier.verify(AttestationVerifier.parseChain(chain), challenge.nonce, policy.current(now), now).also {
                    if (it.verifiedBootKey != device.verifiedBootKey) {
                        throw AttestationException(AttestationFailure.DIFFERENT_DEVICE, "the boot chain is not the enrolled device's")
                    }
                }
            } catch (e: AttestationException) {
                record(deviceId, challengeId, e.failure, null)
                quarantine(device, "attestation failed: ${e.failure}", "device:$deviceId")
                return AttestationOutcome.Failed(e.failure)
            }
        val attestation = record(deviceId, challengeId, null, verified)
        if (device.status == DeviceStatus.QUARANTINED) {
            val release = device.releaseApproval ?: return AttestationOutcome.StillQuarantined(deviceId)
            if (releaseUsed(release)) return AttestationOutcome.StillQuarantined(deviceId)
            update(device, DeviceStatus.ACTIVE, reason = null, approval = release)
            audit.record(ENTITY, deviceId.toString(), "device:$deviceId", "RELEASED", after = mapOf("approval" to release.toString()))
        } else {
            jdbc
                .sql("UPDATE devices SET last_attested_at = now(), version = version + 1 WHERE id = :id")
                .param("id", deviceId)
                .update()
        }
        return AttestationOutcome.Passed(deviceId, issueTicket(deviceId, attestation))
    }

    /** Quarantines [deviceId] at once, e.g. on a DEVICE_INTEGRITY_FAILED report or an operator's decision. */
    @Transactional
    fun quarantine(
        deviceId: UUID,
        reason: String,
        actor: String,
    ) {
        val device = lock(deviceId) ?: throw IllegalArgumentException("unknown device $deviceId")
        quarantine(device, reason, actor)
    }

    /** True when [token] is a current ticket of [deviceId] and the device is ACTIVE. */
    @Transactional(readOnly = true)
    fun validTicket(
        deviceId: UUID,
        token: String,
        now: Instant = Instant.now(),
    ): Boolean =
        jdbc
            .sql(
                """
                SELECT count(*) FROM integrity_tickets t JOIN devices d ON d.id = t.device_id
                WHERE t.device_id = :device AND t.token_hash = :hash AND d.status = 'ACTIVE'
                  AND t.issued_at <= :now AND t.expires_at > :now
                """.trimIndent(),
            ).param("device", deviceId)
            .param("hash", sha256(token.toByteArray()))
            .param("now", Timestamp.from(now))
            .query(Long::class.java)
            .single() == 1L

    @Transactional(readOnly = true)
    fun find(deviceId: UUID): Device? =
        jdbc
            .sql("SELECT * FROM devices WHERE id = :id")
            .param("id", deviceId)
            .query { rs, _ -> rs.toDevice() }
            .optional()
            .orElse(null)

    /** Records an approved RELEASE_DEVICE: the device becomes ACTIVE at its next passing attestation. */
    internal fun approveRelease(
        deviceId: UUID,
        approval: Approval,
    ) {
        val device = lock(deviceId) ?: throw IllegalArgumentException("unknown device $deviceId")
        require(device.status == DeviceStatus.QUARANTINED) { "device $deviceId is not quarantined" }
        jdbc
            .sql("UPDATE devices SET release_approval = :approval, version = version + 1 WHERE id = :id")
            .param("approval", approval.id)
            .param("id", deviceId)
            .update()
        audit.record(
            ENTITY,
            deviceId.toString(),
            approval.decidedBy!!,
            "RELEASE_APPROVED",
            after =
                mapOf(
                    "approval" to approval.id.toString(),
                ),
        )
    }

    private fun quarantine(
        device: Device,
        reason: String,
        actor: String,
    ) {
        if (device.status == DeviceStatus.QUARANTINED) return
        update(device, DeviceStatus.QUARANTINED, reason, approval = null)
        audit.record(ENTITY, device.id.toString(), actor, "QUARANTINED", after = mapOf("reason" to reason))
        log.warn("device {} quarantined: {}", device.id, reason)
    }

    private fun update(
        device: Device,
        status: DeviceStatus,
        reason: String?,
        approval: UUID?,
    ) {
        jdbc
            .sql(
                """
                UPDATE devices SET status = :status, quarantine_reason = :reason,
                       release_approval = CASE WHEN :status = 'QUARANTINED' THEN NULL ELSE coalesce(CAST(:approval AS uuid), release_approval) END,
                       last_attested_at = CASE WHEN :status = 'ACTIVE' THEN now() ELSE last_attested_at END,
                       version = version + 1
                WHERE id = :id
                """.trimIndent(),
            ).param("status", status.name)
            .param("reason", reason)
            .param("approval", approval)
            .param("id", device.id)
            .update()
    }

    private fun challenge(
        purpose: ChallengePurpose,
        deviceId: UUID?,
    ): DeviceChallenge {
        val id = ids.next()
        val nonce = ByteArray(32).also(random::nextBytes)
        val expiresAt =
            jdbc
                .sql(
                    """
                    INSERT INTO device_challenges (id, nonce, purpose, device_id, expires_at)
                    VALUES (:id, :nonce, :purpose, :device, now() + CAST(:ttl AS interval))
                    RETURNING expires_at
                    """.trimIndent(),
                ).param("id", id)
                .param("nonce", nonce)
                .param("purpose", purpose.name)
                .param("device", deviceId)
                .param("ttl", "${challengeTtl.toSeconds()} seconds")
                .query(Timestamp::class.java)
                .single()
                .toInstant()
        return DeviceChallenge(id, nonce, expiresAt)
    }

    /** Marks the challenge used whatever happens next: one attempt per challenge. */
    private fun consume(
        id: UUID,
        purpose: ChallengePurpose,
        deviceId: UUID?,
        now: Instant,
    ): Consumed {
        val row =
            jdbc
                .sql("SELECT nonce, purpose, device_id, expires_at, used_at FROM device_challenges WHERE id = :id FOR UPDATE")
                .param("id", id)
                .query { rs, _ ->
                    ChallengeRow(
                        rs.getBytes("nonce"),
                        ChallengePurpose.valueOf(rs.getString("purpose")),
                        rs.getObject("device_id", UUID::class.java),
                        rs.getTimestamp("expires_at").toInstant(),
                        rs.getTimestamp("used_at") != null,
                    )
                }.optional()
                .orElse(null) ?: return Consumed.Refused(RequestFailure.CHALLENGE_UNKNOWN)
        if (row.used) return Consumed.Refused(RequestFailure.CHALLENGE_USED)
        jdbc
            .sql("UPDATE device_challenges SET used_at = now() WHERE id = :id")
            .param("id", id)
            .update()
        if (row.purpose != purpose || row.deviceId != deviceId) return Consumed.Refused(RequestFailure.CHALLENGE_NOT_FOR_THIS_DEVICE)
        if (!now.isBefore(row.expiresAt)) return Consumed.Refused(RequestFailure.CHALLENGE_EXPIRED)
        return Consumed.Fresh(row.nonce)
    }

    private fun record(
        deviceId: UUID?,
        challengeId: UUID,
        failure: AttestationFailure?,
        verified: VerifiedAttestation?,
    ): UUID {
        val id = ids.next()
        jdbc
            .sql(
                """
                INSERT INTO device_attestations (id, device_id, challenge_id, outcome, failure, security_level, os_patch_level)
                VALUES (:id, :device, :challenge, :outcome, :failure, :level, :patch)
                """.trimIndent(),
            ).param("id", id)
            .param("device", deviceId)
            .param("challenge", challengeId)
            .param("outcome", if (failure == null) "PASSED" else "FAILED")
            .param("failure", failure?.name)
            .param("level", verified?.securityLevel?.name)
            .param("patch", verified?.osPatchLevel)
            .update()
        return id
    }

    private fun issueTicket(
        deviceId: UUID,
        attestationId: UUID,
    ): IntegrityTicket {
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))
        val expiresAt =
            jdbc
                .sql(
                    """
                    INSERT INTO integrity_tickets (id, device_id, attestation_id, token_hash, expires_at)
                    VALUES (:id, :device, :attestation, :hash, now() + CAST(:ttl AS interval))
                    RETURNING expires_at
                    """.trimIndent(),
                ).param("id", ids.next())
                .param("device", deviceId)
                .param("attestation", attestationId)
                .param("hash", sha256(token.toByteArray()))
                .param("ttl", "${ticketTtl.toSeconds()} seconds")
                .query(Timestamp::class.java)
                .single()
                .toInstant()
        return IntegrityTicket(token, expiresAt)
    }

    /** Whether [signature] is [device]'s key's signature over [data]. */
    fun verifySignature(
        device: Device,
        data: ByteArray,
        signature: ByteArray,
    ): Boolean =
        try {
            val key = keyOf(device.publicKey)
            val algorithm =
                when (key) {
                    is ECPublicKey -> "SHA256withECDSA"
                    is RSAPublicKey -> "SHA256withRSA"
                    else -> "Ed25519"
                }
            Signature.getInstance(algorithm).run {
                initVerify(key)
                update(data)
                verify(signature)
            }
        } catch (e: Exception) {
            false
        }

    private fun keyOf(encoded: ByteArray): PublicKey {
        val spec = java.security.spec.X509EncodedKeySpec(encoded)
        for (algorithm in listOf("EC", "Ed25519", "RSA")) {
            runCatching {
                return java.security.KeyFactory
                    .getInstance(algorithm)
                    .generatePublic(spec)
            }
        }
        throw IllegalStateException("unsupported device key")
    }

    private fun releaseUsed(approval: UUID) =
        jdbc
            .sql("SELECT count(*) FROM device_status_changes WHERE approval_id = :approval")
            .param("approval", approval)
            .query(Long::class.java)
            .single() > 0

    private fun lock(deviceId: UUID): Device? =
        jdbc
            .sql("SELECT * FROM devices WHERE id = :id FOR UPDATE")
            .param("id", deviceId)
            .query { rs, _ -> rs.toDevice() }
            .optional()
            .orElse(null)

    private fun findByFingerprint(fingerprint: String): UUID? =
        jdbc
            .sql("SELECT id FROM devices WHERE key_fingerprint = :fingerprint")
            .param("fingerprint", fingerprint)
            .query(UUID::class.java)
            .optional()
            .orElse(null)

    private fun java.sql.ResultSet.toDevice() =
        Device(
            id = getObject("id", UUID::class.java),
            label = getString("label"),
            status = DeviceStatus.valueOf(getString("status")),
            publicKey = getBytes("public_key"),
            verifiedBootKey = getString("verified_boot_key"),
            quarantineReason = getString("quarantine_reason"),
            releaseApproval = getObject("release_approval", UUID::class.java),
            version = getLong("version"),
        )

    private class ChallengeRow(
        val nonce: ByteArray,
        val purpose: ChallengePurpose,
        val deviceId: UUID?,
        val expiresAt: Instant,
        val used: Boolean,
    )

    private sealed interface Consumed {
        class Fresh(
            val nonce: ByteArray,
        ) : Consumed

        class Refused(
            val failure: RequestFailure,
        ) : Consumed
    }

    companion object {
        const val ENTITY = "device"
        private val log = LoggerFactory.getLogger(Devices::class.java)

        internal fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).toHex()
    }
}

/** RELEASE_DEVICE {deviceId}: lets a quarantined device become ACTIVE again at its next passing attestation. */
@Component
class ReleaseDeviceHandler(
    private val devices: Devices,
) : ApprovalHandler {
    override val action = "RELEASE_DEVICE"

    override fun validate(payload: Map<String, Any?>) {
        UUID.fromString(payload["deviceId"] as? String ?: throw IllegalArgumentException("RELEASE_DEVICE needs 'deviceId'"))
    }

    override fun execute(approval: Approval) {
        validate(approval.payload)
        devices.approveRelease(UUID.fromString(approval.string("deviceId")), approval)
    }
}

/** The policy in force: package, allowed signing digests and minimum patch level, from configuration. */
class AttestationPolicySource(
    private val packageName: String,
    private val signingDigests: Set<String>,
    private val minOsPatchLevel: Int?,
    private val maxPatchAgeMonths: Long,
) {
    fun current(now: Instant) =
        AttestationPolicy(
            packageName,
            signingDigests,
            minOsPatchLevel ?: AttestationVerifier.minimumPatchLevel(now, maxPatchAgeMonths),
        )
}

/**
 * Google's attestation status list, fetched over HTTPS and kept in memory. [refresh] runs hourly; a list older than
 * [maxAge] (or none at all) makes every attestation fail closed with REVOCATION_UNAVAILABLE.
 */
class GoogleRevocationStatus(
    private val url: String,
    private val maxAge: Duration,
    timeout: Duration,
) : RevocationStatus {
    private val http =
        RestClient
            .builder()
            .requestFactory(
                JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(timeout).build()).apply { setReadTimeout(timeout) },
            ).build()
    private val json = JsonMapper.builder().build()

    @Volatile private var cached: Pair<Instant, Set<String>>? = null

    override fun revokedSerials(): Set<String> {
        val current = cached
        if (current != null && Duration.between(current.first, Instant.now()) < maxAge) return current.second
        refresh()
        return cached?.second ?: throw IllegalStateException("no attestation status list")
    }

    fun refresh() {
        try {
            val body =
                http
                    .get()
                    .uri(url)
                    .retrieve()
                    .body(String::class.java) ?: return
            val entries = json.readTree(body).path("entries")
            require(entries.isObject) { "status list without entries" }
            cached = Instant.now() to entries.propertyNames().map(AttestationVerifier::normalizeSerial).toSet()
        } catch (e: Exception) {
            log.warn("attestation status list refresh failed: {}", e.javaClass.simpleName)
        }
    }

    private companion object {
        val log = LoggerFactory.getLogger(GoogleRevocationStatus::class.java)
    }
}

@Configuration(proxyBeanMethods = false)
class DeviceAttestationConfiguration {
    @Bean
    fun trustedAttestationRoots(
        resources: ResourceLoader,
        @Value("\${devices.attestation.roots:classpath:attestation/google-roots.pem}") location: String,
    ) = TrustedRoots(resources.getResource(location).getContentAsString(Charsets.UTF_8))

    @Bean
    fun googleRevocationStatus(
        @Value("\${devices.attestation.status-url:https://android.googleapis.com/attestation/status}") url: String,
        @Value("\${devices.attestation.status-max-age:PT24H}") maxAge: Duration,
    ) = GoogleRevocationStatus(url, maxAge, Duration.ofSeconds(10))

    @Bean
    fun attestationVerifier(
        roots: TrustedRoots,
        revocations: RevocationStatus,
    ) = AttestationVerifier(roots, revocations)

    @Bean
    fun attestationPolicySource(
        @Value("\${devices.attestation.package-name:et.escrow.ussdmanager}") packageName: String,
        @Value("\${devices.attestation.signing-cert-sha256:}") digests: String,
        @Value("\${devices.attestation.min-os-patch-level:}") minPatch: String,
        @Value("\${devices.attestation.max-patch-age-months:12}") maxAge: Long,
    ) = AttestationPolicySource(
        packageName,
        digests
            .split(',')
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toSet(),
        minPatch.ifBlank { null }?.let { AttestationPolicy.patchLevel(java.time.YearMonth.parse(it)) },
        maxAge,
    )
}

@Component
@ConditionalOnProperty(prefix = "devices.attestation.status-refresh", name = ["enabled"], havingValue = "true", matchIfMissing = true)
class RevocationRefreshJob(
    private val status: GoogleRevocationStatus,
) {
    @Scheduled(
        fixedDelayString = "\${devices.attestation.status-refresh.interval:PT1H}",
        initialDelayString = "\${devices.attestation.status-refresh.initial-delay:PT5M}",
    )
    fun run() = status.refresh()
}
