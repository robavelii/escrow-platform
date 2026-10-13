package et.escrow.payments

import et.escrow.audit.AuditTrail
import et.escrow.shared.Ids
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.security.MessageDigest
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** An event pushed to us by a provider or a payment device, as received. */
data class InboundEvent(
    /** Who sent it, e.g. `provider:chapa` or `device:<device-id>`. */
    val source: String,
    /** The sender's unique ID for the event (webhook event ID, Telebirr transaction ID); redeliveries repeat it. */
    val dedupeKey: String,
    /** What happened, e.g. `payout.succeeded` or `sms.credit`. Selects the handler. */
    val eventType: String,
    /** The body as received, JSON. Adapters redact PINs and other secrets before it gets here. */
    val payload: String,
    /** The adapter's verdict on the sender's signature. Unsigned or forged events are kept but never processed. */
    val signatureValid: Boolean,
) {
    init {
        require(SOURCE.matches(source)) { "invalid event source: '$source'" }
        require(dedupeKey.length in 1..200) { "dedupe key must be 1..200 characters" }
        require(TYPE.matches(eventType)) { "invalid event type: '$eventType'" }
    }

    private companion object {
        val SOURCE = Regex("^[a-z][a-z_]*:[a-z0-9][a-z0-9_.-]*$")
        val TYPE = Regex("^[a-z][a-z0-9_.]*$")
    }
}

enum class InboxStatus {
    /** Stored for processing. */
    ACCEPTED,

    /** Already stored with the same content: a redelivery. Acknowledge it and do nothing. */
    DUPLICATE,

    /** Already stored with DIFFERENT content under the same key. Not stored; recorded in the audit trail. */
    CONFLICT,

    /** The signature was not valid. Stored for forensics, never processed. */
    REJECTED,
}

data class InboxReceipt(
    val eventId: UUID,
    val status: InboxStatus,
)

enum class InboxOutcome { PROCESSED, IGNORED, REJECTED, FAILED }

data class InboxEvent(
    val id: UUID,
    val source: String,
    val dedupeKey: String,
    val eventType: String,
    val payload: String,
    val receivedAt: Instant,
    val attempts: Int,
    val lastError: String?,
    val outcome: InboxOutcome?,
)

/**
 * Handles one or more event types from the inbox.
 *
 * [handle] runs inside the inbox's transaction, under a savepoint: its database work commits together with the event
 * being marked processed, or is undone entirely if it throws. Throwing means "try again later", which is how a handler
 * deals with an event that arrives before what it refers to (a webhook ahead of its payout's commit). Handlers must be
 * idempotent, and a provider event must be confirmed by a status lookup before money moves on it.
 */
interface InboxHandler {
    val eventTypes: Set<String>

    fun handle(event: InboxEvent)
}

data class InboxRun(
    val processed: Int = 0,
    val ignored: Int = 0,
    val retrying: Int = 0,
    val failed: Int = 0,
) {
    val total: Int get() = processed + ignored + retrying + failed
}

/**
 * The deduplicated inbox for provider and device events.
 *
 * [receive] stores an event and returns at once, so a webhook can be acknowledged before any processing happens.
 * [processDue] hands stored events to their [InboxHandler], one event per transaction, claimed with SKIP LOCKED so
 * parallel processors never take the same one. A failing handler is retried with exponential backoff, up to
 * [maxAttempts]; then the event is FAILED and waits for an operator.
 */
@Service
class EventInbox(
    private val jdbc: JdbcClient,
    private val ids: Ids,
    private val audit: AuditTrail,
    private val tx: TransactionTemplate,
    transactionManager: PlatformTransactionManager,
    handlers: List<InboxHandler>,
    @param:Value("\${payments.inbox.max-attempts:10}") private val maxAttempts: Int,
    @param:Value("\${payments.inbox.base-backoff:PT5S}") private val baseBackoff: Duration,
    @param:Value("\${payments.inbox.max-backoff:PT10M}") private val maxBackoff: Duration,
) {
    private val handlers: Map<String, InboxHandler> =
        buildMap {
            for (handler in handlers) {
                for (type in handler.eventTypes) {
                    require(put(type, handler) == null) { "more than one inbox handler for '$type'" }
                }
            }
        }

    private val savepoint =
        TransactionTemplate(transactionManager).apply { propagationBehavior = TransactionDefinition.PROPAGATION_NESTED }

    /** Stores [event] unless it is a redelivery. Safe to call any number of times, concurrently. */
    @Transactional
    fun receive(event: InboundEvent): InboxReceipt {
        val id = ids.next()
        val hash = sha256(event.payload)
        if (!event.signatureValid) {
            insert(id, event, hash, onConflict = "", rejected = true)
            log.warn("inbox event from {} rejected: invalid signature (stored as {})", event.source, id)
            return InboxReceipt(id, InboxStatus.REJECTED)
        }
        if (insert(id, event, hash, onConflict = "ON CONFLICT (source, dedupe_key) WHERE signature_valid DO NOTHING", rejected = false) ==
            1
        ) {
            return InboxReceipt(id, InboxStatus.ACCEPTED)
        }
        val (existingId, existingHash) =
            jdbc
                .sql("SELECT id, payload_hash FROM event_inbox WHERE source = :source AND dedupe_key = :key AND signature_valid")
                .param("source", event.source)
                .param("key", event.dedupeKey)
                .query { rs, _ -> rs.getObject("id", UUID::class.java) to rs.getString("payload_hash") }
                .single()
        if (existingHash == hash) return InboxReceipt(existingId, InboxStatus.DUPLICATE)
        audit.record(ENTITY, existingId.toString(), event.source, "CONFLICTING_REDELIVERY", after = mapOf("payloadHash" to hash))
        log.warn("inbox event {} from {} redelivered with different content; kept the original", existingId, event.source)
        return InboxReceipt(existingId, InboxStatus.CONFLICT)
    }

    @Transactional(readOnly = true)
    fun find(id: UUID): InboxEvent? =
        jdbc
            .sql("SELECT * FROM event_inbox WHERE id = :id")
            .param("id", id)
            .query { rs, _ -> rs.toEvent() }
            .optional()
            .orElse(null)

    /** Processes events due by [asOf], oldest first, until none is left or [batchSize] have been handled. */
    fun processDue(
        asOf: Instant = Instant.now(),
        batchSize: Int = 100,
    ): InboxRun {
        var run = InboxRun()
        while (run.total < batchSize) {
            val outcome = tx.execute { processOne(asOf) } ?: break
            run =
                when (outcome) {
                    Step.PROCESSED -> run.copy(processed = run.processed + 1)
                    Step.IGNORED -> run.copy(ignored = run.ignored + 1)
                    Step.RETRYING -> run.copy(retrying = run.retrying + 1)
                    Step.FAILED -> run.copy(failed = run.failed + 1)
                }
        }
        return run
    }

    private fun processOne(asOf: Instant): Step? {
        val event =
            jdbc
                .sql(
                    """
                    SELECT * FROM event_inbox
                    WHERE processed_at IS NULL AND signature_valid AND next_attempt_at <= :asOf
                    ORDER BY next_attempt_at, seq
                    LIMIT 1
                    FOR UPDATE SKIP LOCKED
                    """.trimIndent(),
                ).param("asOf", Timestamp.from(asOf))
                .query { rs, _ -> rs.toEvent() }
                .optional()
                .orElse(null) ?: return null

        val handler = handlers[event.eventType]
        if (handler == null) {
            finish(event.id, InboxOutcome.IGNORED, error = null, attempts = event.attempts)
            return Step.IGNORED
        }
        val error =
            try {
                savepoint.executeWithoutResult { handler.handle(event) }
                null
            } catch (e: Exception) {
                e
            }
        val attempts = event.attempts + 1
        if (error == null) {
            finish(event.id, InboxOutcome.PROCESSED, error = null, attempts = attempts)
            return Step.PROCESSED
        }
        val message = "${error.javaClass.simpleName}: ${error.message}".take(MAX_ERROR)
        if (attempts >= maxAttempts) {
            finish(event.id, InboxOutcome.FAILED, message, attempts)
            log.error("inbox event {} ({}) failed {} times and needs an operator", event.id, event.eventType, attempts)
            return Step.FAILED
        }
        jdbc
            .sql("UPDATE event_inbox SET attempts = :attempts, last_error = :error, next_attempt_at = :next WHERE id = :id")
            .param("attempts", attempts)
            .param("error", message)
            .param("next", Timestamp.from(asOf.plus(backoff(attempts))))
            .param("id", event.id)
            .update()
        return Step.RETRYING
    }

    /** Exponential: base, 2×base, 4×base, … capped at [maxBackoff]. */
    internal fun backoff(attempts: Int): Duration {
        val factor = 1L shl (attempts - 1).coerceIn(0, 30)
        val delay = baseBackoff.multipliedBy(factor)
        return if (delay > maxBackoff || delay.isNegative) maxBackoff else delay
    }

    private fun finish(
        id: UUID,
        outcome: InboxOutcome,
        error: String?,
        attempts: Int,
    ) {
        jdbc
            .sql(
                "UPDATE event_inbox SET processed_at = now(), outcome = :outcome, last_error = :error, attempts = :attempts WHERE id = :id",
            ).param("outcome", outcome.name)
            .param("error", error)
            .param("attempts", attempts)
            .param("id", id)
            .update()
    }

    private fun insert(
        id: UUID,
        event: InboundEvent,
        hash: String,
        onConflict: String,
        rejected: Boolean,
    ): Int =
        jdbc
            .sql(
                """
                INSERT INTO event_inbox (id, source, dedupe_key, event_type, payload, payload_hash, signature_valid, processed_at, outcome)
                VALUES (:id, :source, :key, :type, CAST(:payload AS jsonb), :hash, :valid,
                        CASE WHEN :rejected THEN now() END, CASE WHEN :rejected THEN 'REJECTED' END)
                $onConflict
                """.trimIndent(),
            ).param("id", id)
            .param("source", event.source)
            .param("key", event.dedupeKey)
            .param("type", event.eventType)
            .param("payload", event.payload)
            .param("hash", hash)
            .param("valid", event.signatureValid)
            .param("rejected", rejected)
            .update()

    private fun sha256(text: String) =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun ResultSet.toEvent() =
        InboxEvent(
            id = getObject("id", UUID::class.java),
            source = getString("source"),
            dedupeKey = getString("dedupe_key"),
            eventType = getString("event_type"),
            payload = getString("payload"),
            receivedAt = getTimestamp("received_at").toInstant(),
            attempts = getInt("attempts"),
            lastError = getString("last_error"),
            outcome = getString("outcome")?.let(InboxOutcome::valueOf),
        )

    private enum class Step { PROCESSED, IGNORED, RETRYING, FAILED }

    companion object {
        const val ENTITY = "inbox_event"
        private const val MAX_ERROR = 1000
        private val log = LoggerFactory.getLogger(EventInbox::class.java)
    }
}

@Component
@ConditionalOnProperty(prefix = "payments.inbox", name = ["enabled"], havingValue = "true", matchIfMissing = true)
class EventInboxJob(
    private val inbox: EventInbox,
) {
    @Scheduled(fixedDelayString = "\${payments.inbox.interval:PT2S}", initialDelayString = "\${payments.inbox.initial-delay:PT20S}")
    fun run() {
        val run = inbox.processDue()
        if (run.total > 0) {
            log.info("inbox: {} processed, {} ignored, {} retrying, {} failed", run.processed, run.ignored, run.retrying, run.failed)
        }
    }

    private companion object {
        val log = LoggerFactory.getLogger(EventInboxJob::class.java)
    }
}
