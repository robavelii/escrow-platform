package et.escrow.escrow

import et.escrow.ops.Approval
import et.escrow.ops.ApprovalHandler
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * RESOLVE_DISPUTE {escrowId, outcome: RELEASE | REFUND}: where a disputed escrow's money goes is decided by two
 * operators. The approval's reason is recorded with the resolution.
 */
@Component
class ResolveDisputeHandler(
    private val escrows: EscrowService,
) : ApprovalHandler {
    override val action = "RESOLVE_DISPUTE"

    override fun validate(payload: Map<String, Any?>) {
        val id = escrowId(payload)
        outcome(payload)
        val state = runCatching { escrows.find(id).state }.getOrNull()
        require(state == EscrowState.DISPUTED) { "escrow $id is ${state ?: "not found"}, not disputed" }
    }

    override fun execute(approval: Approval) {
        validate(approval.payload)
        escrows.resolveDispute(
            escrowId(approval.payload),
            approval.decidedBy!!,
            releaseToSeller = outcome(approval.payload) == Outcome.RELEASE,
            note = "approval ${approval.id}: ${approval.reason}",
        )
    }

    private enum class Outcome { RELEASE, REFUND }

    private fun escrowId(payload: Map<String, Any?>) =
        (payload["escrowId"] as? String)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            ?: throw IllegalArgumentException("RESOLVE_DISPUTE needs an 'escrowId'")

    private fun outcome(payload: Map<String, Any?>) =
        Outcome.entries.find { it.name == payload["outcome"] }
            ?: throw IllegalArgumentException("RESOLVE_DISPUTE needs 'outcome' RELEASE or REFUND")
}
