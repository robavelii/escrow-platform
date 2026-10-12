package et.escrow.ledger

import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Configuration
import org.springframework.dao.DataAccessException
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/** Periodically snapshots SNAPSHOT-strategy balances so balance reads only sum recent entries. */
@Component
@ConditionalOnProperty(prefix = "ledger.snapshots", name = ["enabled"], havingValue = "true", matchIfMissing = true)
class LedgerSnapshotJob(
    private val ledger: LedgerService,
) {
    @Scheduled(fixedDelayString = "\${ledger.snapshots.interval:PT5M}", initialDelayString = "\${ledger.snapshots.initial-delay:PT1M}")
    fun snapshot() {
        try {
            val accounts = ledger.snapshotBalances()
            if (accounts > 0) log.info("ledger snapshot recorded for {} accounts", accounts)
        } catch (e: DataAccessException) {
            // Typically a lock timeout under heavy posting; the next run catches up.
            log.warn("ledger snapshot skipped: {}", e.mostSpecificCause.message)
        }
    }

    private companion object {
        val log = LoggerFactory.getLogger(LedgerSnapshotJob::class.java)
    }
}

@Configuration(proxyBeanMethods = false)
@EnableScheduling
class LedgerSchedulingConfiguration
