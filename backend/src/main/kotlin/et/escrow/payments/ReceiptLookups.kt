package et.escrow.payments

import et.escrow.audit.AuditTrail
import et.escrow.shared.Ids
import et.escrow.shared.Money
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import java.util.UUID

/** What an operator learns about a Telebirr transaction: the provider's receipt, and whether our ledger has it. */
data class ReceiptLookup(
    /** Sent as the verifier's idempotency key; polling a queued lookup reuses it. */
    val lookupId: UUID,
    val outcome: VerificationOutcome,
    val recorded: RecordedReceipt?,
)

class VerifierUnavailableException : PaymentException("no transaction verifier is configured")

/**
 * Verify.ET lookups for operators (roadmap 4.4): checking a payout's or a deposit's transaction ID before deciding on
 * it. Each lookup is audited under the operator, with the reference masked. It decides nothing by itself.
 */
@Service
class ReceiptLookups(
    private val verifiers: List<ReferenceVerifier>,
    private val jdbc: JdbcClient,
    private val ids: Ids,
    private val audit: AuditTrail,
) {
    fun lookup(
        reference: String,
        operator: String,
    ): ReceiptLookup {
        val lookupId = ids.next()
        val request = VerificationRequest(lookupId, PROVIDER, reference)
        return finish(lookupId, request, verifier().verify(request), operator, "LOOKED_UP")
    }

    fun poll(
        lookupId: UUID,
        reference: String,
        requestId: String,
        operator: String,
    ): ReceiptLookup {
        val request = VerificationRequest(lookupId, PROVIDER, reference)
        return finish(lookupId, request, verifier().poll(request, requestId), operator, "POLLED")
    }

    private fun finish(
        lookupId: UUID,
        request: VerificationRequest,
        outcome: VerificationOutcome,
        operator: String,
        action: String,
    ): ReceiptLookup {
        audit.record(
            ENTITY,
            lookupId.toString(),
            operator,
            action,
            after = mapOf("reference" to masked(request.reference), "outcome" to outcome.javaClass.simpleName),
        )
        return ReceiptLookup(lookupId, outcome, recorded(request.reference))
    }

    private fun recorded(transactionId: String): RecordedReceipt? =
        jdbc
            .sql("SELECT * FROM telebirr_receipts WHERE transaction_id = :txn")
            .param("txn", transactionId)
            .query { rs, _ ->
                RecordedReceipt(
                    rs.getString("transaction_id"),
                    rs.getString("wallet"),
                    Money.ofCentimes(rs.getLong("amount")),
                    ReceiptSource.valueOf(rs.getString("recorded_by")),
                    ReceiptAllocation.valueOf(rs.getString("allocation")),
                    rs.getObject("escrow_id", UUID::class.java),
                )
            }.optional()
            .orElse(null)

    private fun verifier() = verifiers.firstOrNull { it.supports(PROVIDER) } ?: throw VerifierUnavailableException()

    private fun masked(reference: String) = reference.take(3) + "*".repeat((reference.length - 5).coerceAtLeast(0)) + reference.takeLast(2)

    companion object {
        const val ENTITY = "verify_et_lookup"
        private const val PROVIDER = "telebirr"
    }
}
