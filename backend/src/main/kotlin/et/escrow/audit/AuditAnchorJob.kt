package et.escrow.audit

import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.dao.DataAccessException
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/** Anchors new audit events every hour and publishes the root outside the database. */
@Component
@ConditionalOnProperty(prefix = "audit.anchors", name = ["enabled"], havingValue = "true", matchIfMissing = true)
class AuditAnchorJob(
    private val audit: AuditTrail,
    private val sink: AnchorSink,
) {
    @Scheduled(fixedDelayString = "\${audit.anchors.interval:PT1H}", initialDelayString = "\${audit.anchors.initial-delay:PT5M}")
    fun anchor() {
        try {
            audit.anchor()?.let(sink::publish)
        } catch (e: DataAccessException) {
            log.warn("audit anchor skipped: {}", e.mostSpecificCause.message)
        }
    }

    private companion object {
        val log = LoggerFactory.getLogger(AuditAnchorJob::class.java)
    }
}

@Configuration(proxyBeanMethods = false)
class AuditConfiguration {
    /**
     * Default sink: a structured log line, which log shipping copies off the database host.
     * Replaced by a write-once object-storage sink when the infrastructure exists (roadmap 5.1).
     */
    @Bean
    @ConditionalOnMissingBean
    fun loggingAnchorSink(): AnchorSink {
        val log = LoggerFactory.getLogger("audit.anchor")
        return AnchorSink { a ->
            log.info(
                "audit anchor id={} from_seq={} through_seq={} leaves={} merkle_root={}",
                a.id,
                a.fromSeq,
                a.throughSeq,
                a.leafCount,
                a.merkleRoot,
            )
        }
    }
}
