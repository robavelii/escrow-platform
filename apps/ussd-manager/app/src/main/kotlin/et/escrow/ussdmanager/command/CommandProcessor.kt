package et.escrow.ussdmanager.command

import et.escrow.ussdmanager.api.DeviceApi
import et.escrow.ussdmanager.api.Envelope
import et.escrow.ussdmanager.api.Poll
import et.escrow.ussdmanager.api.RequestSigner
import et.escrow.ussdmanager.api.Ticket
import et.escrow.ussdmanager.journal.Journal
import et.escrow.ussdmanager.journal.JournalState

/** How an execution ended. Anything thrown during execution is UNKNOWN: the command may have run. */
data class ExecutionResult(
    val status: Status,
    val reason: String? = null,
    val evidence: Map<String, String> = emptyMap(),
) {
    enum class Status { SUCCEEDED, FAILED, UNKNOWN }
}

/** Carries out a verified command. The USSD executor arrives with roadmap 3.4; until then nothing is supported. */
interface CommandExecutor {
    fun supports(type: CommandType): Boolean

    /** Called only after STARTED is on disk. [ussdDone] records that the USSD session finished, before evidence. */
    fun execute(
        command: Command,
        ussdDone: () -> Unit,
    ): ExecutionResult
}

object NoExecutor : CommandExecutor {
    override fun supports(type: CommandType) = false

    override fun execute(
        command: Command,
        ussdDone: () -> Unit,
    ): ExecutionResult = error("no command executor")
}

sealed interface Step {
    data object NoTicket : Step

    data object Idle : Step

    data class Handled(
        val commandId: String?,
        val outcome: String,
    ) : Step
}

/**
 * Runs the command channel: polls for commands, verifies them, journals every step before taking it, executes, and
 * reports. It never executes a command twice:
 * - a command id already in the journal is refused (the journal survives restarts);
 * - STARTED is forced to storage before the executor runs, and recovery never runs the executor: a command that may
 *   have started is reported UNKNOWN, one that cannot have started is reported REJECTED.
 */
class CommandProcessor(
    private val api: DeviceApi,
    private val signer: RequestSigner,
    private val tickets: TicketManager,
    private val verifier: CommandVerifier,
    private val journal: Journal,
    private val executor: CommandExecutor = NoExecutor,
) {
    /** Finishes every command a previous run left unreported. Call before polling. Returns how many were finished. */
    fun recover(): Int {
        val unfinished = journal.unfinished()
        if (unfinished.isEmpty()) return 0
        val ticket = tickets.current() ?: return 0
        for (entry in unfinished) {
            when (entry.state) {
                JournalState.RECEIVED, JournalState.VERIFIED -> {
                    journal.append(entry.commandId, JournalState.REJECTED, mapOf("reason" to "interrupted before start"))
                    report(ticket, entry.commandId, "REJECTED", "interrupted before start")
                }
                JournalState.REJECTED -> report(ticket, entry.commandId, "REJECTED", entry.data["reason"])
                JournalState.STARTED, JournalState.USSD_DONE ->
                    report(
                        ticket,
                        entry.commandId,
                        "UNKNOWN",
                        "interrupted after start (${entry.state})",
                    )
                JournalState.CONFIRMED ->
                    report(
                        ticket,
                        entry.commandId,
                        entry.data.getValue("status"),
                        entry.data["reason"],
                        evidence(entry.data),
                    )
                JournalState.REPORTED -> Unit
            }
        }
        return unfinished.size
    }

    /** One long poll and, if a command arrived, everything that follows from it. */
    fun step(): Step {
        val ticket = tickets.current() ?: return Step.NoTicket
        return when (val poll = api.nextCommand(signer, ticket)) {
            Poll.Empty -> Step.Idle
            Poll.TicketRequired -> {
                tickets.invalidate()
                Step.NoTicket
            }
            is Poll.Received -> handle(ticket, poll.envelope)
        }
    }

    private fun handle(
        ticket: Ticket,
        envelope: Envelope,
    ): Step {
        when (val verification = verifier.verify(envelope, journal::seen)) {
            is Verification.Invalid -> {
                val id = verification.id
                // A replayed id belongs to a command we already handled: leave its record and its report alone.
                if (id != null && !verification.replay) reject(ticket, id, verification.reason)
                return Step.Handled(id, "rejected: ${verification.reason}")
            }
            is Verification.Valid -> {
                val command = verification.command
                journal.append(command.id, JournalState.RECEIVED, mapOf("type" to command.type.name))
                journal.append(command.id, JournalState.VERIFIED)
                api.ack(signer, ticket, command.id, "VERIFIED")
                if (!executor.supports(command.type)) {
                    journal.append(command.id, JournalState.REJECTED, mapOf("reason" to "unsupported on this device"))
                    report(ticket, command.id, "REJECTED", "unsupported on this device")
                    return Step.Handled(command.id, "rejected: unsupported")
                }
                return execute(ticket, command)
            }
        }
    }

    private fun execute(
        ticket: Ticket,
        command: Command,
    ): Step {
        journal.append(command.id, JournalState.STARTED)
        api.ack(signer, ticket, command.id, "STARTED")
        val result =
            try {
                executor.execute(command) { journal.append(command.id, JournalState.USSD_DONE) }
            } catch (e: Exception) {
                ExecutionResult(ExecutionResult.Status.UNKNOWN, "execution interrupted (${e.javaClass.simpleName})")
            }
        journal.append(
            command.id,
            JournalState.CONFIRMED,
            mapOf("status" to result.status.name, "reason" to (result.reason ?: "")) + evidenceKeys(result.evidence),
        )
        report(ticket, command.id, result.status.name, result.reason, result.evidence)
        return Step.Handled(command.id, result.status.name)
    }

    private fun reject(
        ticket: Ticket,
        id: String,
        reason: String,
    ) {
        journal.append(id, JournalState.RECEIVED)
        journal.append(id, JournalState.REJECTED, mapOf("reason" to reason))
        report(ticket, id, "REJECTED", reason)
    }

    /** Sends the outcome, then marks it REPORTED. If sending fails, the record stays and recovery sends it later. */
    private fun report(
        ticket: Ticket,
        id: String,
        status: String,
        reason: String?,
        evidence: Map<String, String> = emptyMap(),
    ) {
        api.result(signer, ticket, id, status, reason?.ifEmpty { null }, evidence)
        journal.append(id, JournalState.REPORTED)
    }

    private fun evidenceKeys(evidence: Map<String, String>) = evidence.mapKeys { EVIDENCE + it.key }

    private fun evidence(data: Map<String, String>) = data.filterKeys { it.startsWith(EVIDENCE) }.mapKeys { it.key.removePrefix(EVIDENCE) }

    private companion object {
        const val EVIDENCE = "evidence."
    }
}
