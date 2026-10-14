package et.escrow.devices

import et.escrow.audit.AuditTrail
import et.escrow.shared.Ids
import org.springframework.beans.factory.annotation.Value
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.security.MessageDigest
import java.security.SecureRandom
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** A code to show the operator once; only its hash is stored. */
data class IssuedEnrolmentCode(
    val id: UUID,
    val code: String,
    val expiresAt: Instant,
) {
    override fun toString() = "IssuedEnrolmentCode($id, expiresAt=$expiresAt)"
}

class TooManyEnrolmentCodesException(
    operator: String,
    max: Int,
) : RuntimeException("$operator already has $max unused enrolment codes")

/**
 * One-time enrolment codes (DEVICE_API.md, "Enrolment"): an operator issues a code in the console and types it on the
 * phone, so a genuine phone running our APK still cannot enrol itself without a person. A code is short-lived
 * ([ttl]), bound to the operator who issued it, used at most once whatever the enrolment's outcome, and each operator
 * holds at most [maxOpen] unused codes.
 */
@Service
class EnrolmentCodes(
    private val jdbc: JdbcClient,
    private val ids: Ids,
    private val audit: AuditTrail,
    @param:Value("\${devices.enrolment-codes.ttl:PT30M}") private val ttl: Duration,
    @param:Value("\${devices.enrolment-codes.max-open:3}") private val maxOpen: Int,
) {
    private val random = SecureRandom()

    init {
        require(ttl > Duration.ZERO && ttl <= Duration.ofHours(1)) { "an enrolment code lives at most an hour" }
    }

    @Transactional
    fun issue(operator: String): IssuedEnrolmentCode {
        // Serialise issuance per operator so the open-code limit cannot be raced past.
        jdbc
            .sql("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))")
            .param("key", "enrolment-codes:$operator")
            .query()
            .singleValue()
        val open =
            jdbc
                .sql("SELECT count(*) FROM enrolment_codes WHERE issued_by = :operator AND used_at IS NULL AND expires_at > now()")
                .param("operator", operator)
                .query(Long::class.java)
                .single()
        if (open >= maxOpen) throw TooManyEnrolmentCodesException(operator, maxOpen)
        val code = (1..CODE_LENGTH).map { ALPHABET[random.nextInt(ALPHABET.length)] }.joinToString("")
        val id = ids.next()
        val expiresAt =
            jdbc
                .sql(
                    """
                    INSERT INTO enrolment_codes (id, code_hash, issued_by, expires_at)
                    VALUES (:id, :hash, :operator, now() + CAST(:ttl AS interval))
                    RETURNING expires_at
                    """.trimIndent(),
                ).param("id", id)
                .param("hash", hash(code))
                .param("operator", operator)
                .param("ttl", "${ttl.toSeconds()} seconds")
                .query(Timestamp::class.java)
                .single()
                .toInstant()
        audit.record(ENTITY, id.toString(), operator, "ISSUED", after = mapOf("expiresAt" to expiresAt.toString()))
        return IssuedEnrolmentCode(id, code.chunked(4).joinToString("-"), expiresAt)
    }

    /**
     * Uses [code] up, inside the enrolment's transaction, and returns its id when it was valid (known, unused, not
     * expired). A code presented once is spent even if the enrolment then fails.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    internal fun consume(code: String): UUID? {
        val normalised = code.uppercase().filter { it in ALPHABET }
        if (normalised.length != CODE_LENGTH) return null
        val row =
            jdbc
                .sql("SELECT id, expires_at, used_at FROM enrolment_codes WHERE code_hash = :hash FOR UPDATE")
                .param("hash", hash(normalised))
                .query {
                    rs,
                    _,
                    ->
                    Triple(rs.getObject("id", UUID::class.java), rs.getTimestamp("expires_at").toInstant(), rs.getTimestamp("used_at"))
                }.optional()
                .orElse(null) ?: return null
        val (id, expiresAt, usedAt) = row
        if (usedAt != null) return null
        jdbc
            .sql("UPDATE enrolment_codes SET used_at = now() WHERE id = :id")
            .param("id", id)
            .update()
        return id.takeIf { Instant.now().isBefore(expiresAt) }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    internal fun attach(
        codeId: UUID,
        deviceId: UUID,
    ) {
        jdbc
            .sql("UPDATE enrolment_codes SET device_id = :device WHERE id = :id")
            .param("device", deviceId)
            .param("id", codeId)
            .update()
    }

    @Transactional(readOnly = true)
    fun issuedBy(codeId: UUID): String =
        jdbc
            .sql("SELECT issued_by FROM enrolment_codes WHERE id = :id")
            .param("id", codeId)
            .query(String::class.java)
            .single()

    private fun hash(code: String) = MessageDigest.getInstance("SHA-256").digest(code.toByteArray()).joinToString("") { "%02x".format(it) }

    companion object {
        const val ENTITY = "enrolment_code"

        /** Crockford base32 without I, L, O, U: easy to read off a screen and type. 12 characters, 60 bits. */
        private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
        private const val CODE_LENGTH = 12
    }
}
