package et.escrow.escrow

import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

enum class TimerKind(
    val event: EscrowEvent,
) {
    DEPOSIT_DEADLINE(EscrowEvent.DEPOSIT_DEADLINE_PASSED),
    INSPECTION_DEADLINE(EscrowEvent.INSPECTION_ELAPSED),
}

enum class TimerOutcome { APPLIED, SUPERSEDED }

data class TimerRun(
    val applied: Int,
    val superseded: Int,
)

/**
 * Fires due deadline timers.
 *
 * Each timer is handled in its own transaction that locks the timer (SKIP LOCKED, so parallel workers never take the
 * same one) and then the escrow (FOR UPDATE, so it serialises with buyer and seller actions). If the escrow has
 * already moved on (deposit arrived, dispute opened), the timer is recorded as SUPERSEDED and nothing else happens;
 * otherwise the deadline transition runs and the timer is recorded as APPLIED in the same transaction.
 */
@Service
class EscrowTimers(
    private val jdbc: JdbcClient,
    private val tx: TransactionTemplate,
    private val escrows: EscrowService,
) {
    fun fireDue(
        asOf: Instant = Instant.now(),
        batchSize: Int = 100,
    ): TimerRun {
        var applied = 0
        var superseded = 0
        while (true) {
            val outcome = tx.execute { fireOne(asOf) } ?: break
            when (outcome) {
                TimerOutcome.APPLIED -> applied++
                TimerOutcome.SUPERSEDED -> superseded++
            }
            if (applied + superseded >= batchSize) break
        }
        return TimerRun(applied, superseded)
    }

    private fun fireOne(asOf: Instant): TimerOutcome? {
        val timer =
            jdbc
                .sql(
                    """
                    SELECT id, escrow_id, kind FROM escrow_timers
                    WHERE fired_at IS NULL AND fire_at <= :asOf
                    ORDER BY fire_at
                    LIMIT 1
                    FOR UPDATE SKIP LOCKED
                    """.trimIndent(),
                ).param("asOf", Timestamp.from(asOf))
                .query {
                    rs,
                    _,
                    ->
                    Triple(
                        rs.getObject("id", UUID::class.java),
                        rs.getObject("escrow_id", UUID::class.java),
                        TimerKind.valueOf(rs.getString("kind")),
                    )
                }.optional()
                .orElse(null) ?: return null
        val (timerId, escrowId, kind) = timer

        val escrow = escrows.lock(escrowId)
        val outcome =
            if (EscrowTransitions.next(escrow.state, kind.event) == null) {
                TimerOutcome.SUPERSEDED
            } else {
                when (kind) {
                    TimerKind.DEPOSIT_DEADLINE -> escrows.expireDeposit(escrowId, ACTOR)
                    TimerKind.INSPECTION_DEADLINE -> escrows.inspectionElapsed(escrowId, ACTOR)
                }
                TimerOutcome.APPLIED
            }
        jdbc
            .sql("UPDATE escrow_timers SET fired_at = now(), outcome = :outcome WHERE id = :id")
            .param("outcome", outcome.name)
            .param("id", timerId)
            .update()
        return outcome
    }

    companion object {
        const val ACTOR = "system:timers"
    }
}

@Component
@ConditionalOnProperty(prefix = "escrow.timers", name = ["enabled"], havingValue = "true", matchIfMissing = true)
class EscrowTimerJob(
    private val timers: EscrowTimers,
) {
    @Scheduled(fixedDelayString = "\${escrow.timers.interval:PT10S}", initialDelayString = "\${escrow.timers.initial-delay:PT30S}")
    fun run() {
        val run = timers.fireDue()
        if (run.applied + run.superseded > 0) log.info("escrow timers: {} applied, {} superseded", run.applied, run.superseded)
    }

    private companion object {
        val log = LoggerFactory.getLogger(EscrowTimerJob::class.java)
    }
}
