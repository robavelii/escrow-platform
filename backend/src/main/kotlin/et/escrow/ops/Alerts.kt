package et.escrow.ops

import et.escrow.audit.AuditTrail
import et.escrow.shared.Ids
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import tools.jackson.core.type.TypeReference
import tools.jackson.databind.json.JsonMapper
import java.sql.ResultSet
import java.util.UUID

/**
 * The alert queue. Raising an alert that is already open for the same kind and subject counts another occurrence and
 * keeps the latest message instead of opening a second one, so a condition that persists does not flood operators.
 * Acknowledging only closes the alert; it never undoes what raised it (a pause still needs maker-checker).
 */
@Service
class Alerts(
    private val jdbc: JdbcClient,
    private val ids: Ids,
    private val audit: AuditTrail,
    private val json: JsonMapper,
) {
    @Transactional
    fun raise(
        kind: String,
        subject: String,
        severity: AlertSeverity,
        message: String,
        details: Map<String, Any?> = emptyMap(),
        actor: String,
    ): Alert {
        val id =
            jdbc
                .sql(
                    """
                    INSERT INTO ops_alerts (id, kind, subject, severity, message, details)
                    VALUES (:id, :kind, :subject, :severity, :message, CAST(:details AS jsonb))
                    ON CONFLICT (kind, subject) WHERE acknowledged_at IS NULL DO UPDATE
                        SET occurrences = ops_alerts.occurrences + 1, last_seen_at = now(), message = excluded.message,
                            details = excluded.details,
                            severity = CASE WHEN ops_alerts.severity = 'CRITICAL' THEN 'CRITICAL' ELSE excluded.severity END
                    RETURNING id
                    """.trimIndent(),
                ).param("id", ids.next())
                .param("kind", kind)
                .param("subject", subject)
                .param("severity", severity.name)
                .param("message", message)
                .param("details", json.writeValueAsString(details))
                .query(UUID::class.java)
                .single()
        val alert = find(id)
        if (alert.occurrences == 1) {
            audit.record(ENTITY, id.toString(), actor, "RAISED", after = mapOf("kind" to kind, "subject" to subject, "message" to message))
            log.error("ALERT {} {} [{}]: {}", severity, kind, subject, message)
        }
        return alert
    }

    @Transactional
    fun acknowledge(
        id: UUID,
        operator: String,
        note: String,
    ): Alert {
        val updated =
            jdbc
                .sql("UPDATE ops_alerts SET acknowledged_by = :operator, note = :note WHERE id = :id AND acknowledged_at IS NULL")
                .param("operator", operator)
                .param("note", note)
                .param("id", id)
                .update()
        if (updated == 0) {
            val existing = find(id)
            throw IllegalStateException("alert ${existing.id} is already acknowledged by ${existing.acknowledgedBy}")
        }
        audit.record(ENTITY, id.toString(), operator, "ACKNOWLEDGED", after = mapOf("note" to note))
        return find(id)
    }

    @Transactional(readOnly = true)
    fun find(id: UUID): Alert =
        jdbc
            .sql("SELECT * FROM ops_alerts WHERE id = :id")
            .param("id", id)
            .query { rs, _ -> rs.toAlert() }
            .optional()
            .orElseThrow { AlertNotFoundException(id) }

    /** Alerts not yet acknowledged, critical first, then oldest first: the operator console's alert queue. */
    @Transactional(readOnly = true)
    fun open(): List<Alert> =
        jdbc
            .sql("SELECT * FROM ops_alerts WHERE acknowledged_at IS NULL ORDER BY severity = 'CRITICAL' DESC, raised_at")
            .query { rs, _ -> rs.toAlert() }
            .list()

    private fun ResultSet.toAlert() =
        Alert(
            id = getObject("id", UUID::class.java),
            kind = getString("kind"),
            subject = getString("subject"),
            severity = AlertSeverity.valueOf(getString("severity")),
            message = getString("message"),
            details = json.readValue(getString("details"), DETAILS),
            raisedAt = getTimestamp("raised_at").toInstant(),
            lastSeenAt = getTimestamp("last_seen_at").toInstant(),
            occurrences = getInt("occurrences"),
            acknowledgedBy = getString("acknowledged_by"),
            acknowledgedAt = getTimestamp("acknowledged_at")?.toInstant(),
            note = getString("note"),
        )

    companion object {
        const val ENTITY = "alert"
        private val DETAILS = object : TypeReference<Map<String, Any?>>() {}
        private val log = LoggerFactory.getLogger(Alerts::class.java)
    }
}
