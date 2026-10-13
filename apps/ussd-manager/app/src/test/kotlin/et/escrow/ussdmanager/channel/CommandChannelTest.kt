package et.escrow.ussdmanager.channel

import et.escrow.ussdmanager.api.RequestSigner
import et.escrow.ussdmanager.api.Ticket
import et.escrow.ussdmanager.command.Command
import et.escrow.ussdmanager.command.CommandExecutor
import et.escrow.ussdmanager.command.CommandProcessor
import et.escrow.ussdmanager.command.CommandType
import et.escrow.ussdmanager.command.CommandVerifier
import et.escrow.ussdmanager.command.ExecutionResult
import et.escrow.ussdmanager.command.Step
import et.escrow.ussdmanager.command.TicketManager
import et.escrow.ussdmanager.journal.Journal
import et.escrow.ussdmanager.journal.JournalState
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A crash inside the executor: an Error, so nothing in the processor catches it, like the process dying. */
class SimulatedCrash : Error("process died")

/** Counts executions; can be told to crash or to throw. */
class CountingExecutor(
    private val behaviour: (Command, () -> Unit) -> ExecutionResult = { _, done ->
        done()
        ExecutionResult(ExecutionResult.Status.SUCCEEDED, evidence = mapOf("telebirrTxn" to "DET1AB2C3D"))
    },
) : CommandExecutor {
    val runs = AtomicInteger()

    override fun supports(type: CommandType) = type == CommandType.PAYOUT

    override fun execute(
        command: Command,
        ussdDone: () -> Unit,
    ): ExecutionResult {
        runs.incrementAndGet()
        return behaviour(command, ussdDone)
    }
}

class CommandChannelTest {
    @get:Rule val folder = TemporaryFolder()

    private val tls = TlsServer()
    private val deviceKey = TestDeviceKey()
    private val attestor = TestAttestor(deviceKey)
    private val signer = RequestSigner("device-1", deviceKey)
    private val backend = FakeBackend("device-1", deviceKey.keys.public).also { tls.server.dispatcher = it }
    private val commandKey = CommandSigner()
    private val journalFile by lazy { File(folder.root, "journal.bin") }
    private val cipher = testCipher()

    @After
    fun stop() = tls.close()

    private fun tickets() = TicketManager(tls.api(), signer, attestor)

    private fun processor(
        executor: CommandExecutor = CountingExecutor(),
        tickets: TicketManager = tickets(),
    ) = CommandProcessor(
        tls.api(),
        signer,
        tickets,
        CommandVerifier(commandKey.keys.public, "device-1"),
        Journal(journalFile, cipher),
        executor,
    )

    private fun queue(json: org.json.JSONObject = commandKey.payout("device-1")): String {
        backend.commands += commandKey.envelope(json)
        return json.getString("id")
    }

    @Test
    fun `a ticket is refreshed by re-attesting with the server's challenge, signed by the device key`() {
        val tickets = tickets()
        tickets.seed(Ticket("enrolment-ticket", Instant.now().plusSeconds(120)))
        val ticket = tickets.current()!!
        assertTrue(ticket.token.startsWith("ticket-"), "less than 3 minutes left, so it re-attested")
        assertEquals(1, attestor.challenges.size)
        val sent = backend.attestations.single()
        assertEquals(RequestSigner.b64(byteArrayOf(9) + attestor.challenges.single()), sent.getJSONArray("chain").getString(0))
        assertEquals(ticket, tickets.current(), "a fresh ticket is reused")
        assertTrue(backend.badSignatures.isEmpty())
    }

    @Test
    fun `a failed attestation locks the device out of every command`() {
        backend.attestationOutcome = 403
        val tickets = tickets()
        assertNull(tickets.current())
        assertEquals("attestation failed: BOOTLOADER_UNLOCKED", tickets.lockedBecause)
        backend.attestationOutcome = 200
        assertNull(tickets.current(), "locked for the life of the process")
        queue()
        assertEquals(Step.NoTicket, processor(tickets = tickets).step())
        assertEquals(1, backend.attestations.size)

        backend.attestationOutcome = 423
        assertNull(tickets().current(), "a quarantined device gets no ticket either")
    }

    @Test
    fun `a rejected ticket is dropped and replaced`() {
        val processor = processor()
        assertEquals(Step.Idle, processor.step())
        backend.ticketRequired = true
        assertEquals(Step.NoTicket, processor.step())
        assertEquals(Step.Idle, processor.step())
        assertEquals(2, backend.attestations.size)
    }

    @Test
    fun `a verified command is journaled, acknowledged, executed once and reported`() {
        val executor = CountingExecutor()
        val id = queue()
        val step = assertIs<Step.Handled>(processor(executor).step())
        assertEquals("SUCCEEDED", step.outcome)
        assertEquals(1, executor.runs.get())
        assertEquals(listOf(id to "VERIFIED", id to "STARTED"), backend.acks)
        val result = backend.results.single()
        assertEquals("SUCCEEDED", result.getString("status"))
        assertEquals("DET1AB2C3D", result.getJSONObject("evidence").getString("telebirrTxn"))
        assertEquals(JournalState.REPORTED, Journal(journalFile, cipher).latest(id)!!.state)
    }

    @Test
    fun `without an executor for it, a command is refused and nothing runs`() {
        val id = queue(commandKey.payout("device-1").put("type", "BALANCE_CHECK").put("payload", org.json.JSONObject()))
        val executor = CountingExecutor()
        processor(executor).step()
        assertEquals(0, executor.runs.get())
        assertEquals("REJECTED", backend.results.single().getString("status"))
        assertEquals(id, backend.results.single().getString("id"))
    }

    @Test
    fun `a replayed command never runs again, even after a restart, and is not reported twice`() {
        val executor = CountingExecutor()
        val json = commandKey.payout("device-1")
        queue(json)
        processor(executor).step()
        queue(json)
        assertIs<Step.Handled>(processor(executor).step())
        assertEquals(1, executor.runs.get())
        assertEquals(1, backend.results.size)
    }

    @Test
    fun `an invalid command is rejected and reported without running`() {
        val executor = CountingExecutor()
        val id = queue(commandKey.payout("device-1", recipient = "123"))
        processor(executor).step()
        backend.commands += CommandSigner().envelope(commandKey.payout("device-1"))
        processor(executor).step()
        assertEquals(0, executor.runs.get())
        assertEquals(listOf(id), backend.results.map { it.getString("id") }, "an unsigned command has no trustworthy id to report")
        assertEquals("payout to an invalid recipient", backend.results.single().getString("reason"))
    }

    @Test
    fun `a crash after STARTED is reported UNKNOWN on restart and never re-executed`() {
        val crashing = CountingExecutor { _, _ -> throw SimulatedCrash() }
        val json = commandKey.payout("device-1")
        queue(json)
        assertFailsWith<SimulatedCrash> { processor(crashing).step() }
        assertEquals(JournalState.STARTED, Journal(journalFile, cipher).latest(json.getString("id"))!!.state)

        val afterReboot = CountingExecutor()
        val restarted = processor(afterReboot)
        assertEquals(1, restarted.recover())
        assertEquals("UNKNOWN", backend.results.single().getString("status"))
        queue(json)
        restarted.step()
        assertEquals(0, afterReboot.runs.get(), "recovery and a resent command both refuse to run it again")
        assertEquals(1, crashing.runs.get())
        assertEquals(0, restarted.recover(), "nothing left to finish")
    }

    @Test
    fun `a crash before STARTED is reported REJECTED because nothing could have run`() {
        val journal = Journal(journalFile, cipher)
        journal.append("11111111-1111-1111-1111-111111111111", JournalState.RECEIVED)
        journal.append("11111111-1111-1111-1111-111111111111", JournalState.VERIFIED)
        assertEquals(1, processor().recover())
        assertEquals("REJECTED", backend.results.single().getString("status"))
        assertEquals("interrupted before start", backend.results.single().getString("reason"))
    }

    @Test
    fun `a result that could not be sent is sent again after a restart, without re-running`() {
        val executor = CountingExecutor()
        backend.failNextResults = 1
        val id = queue()
        assertFailsWith<IOException> { processor(executor).step() }
        assertEquals(JournalState.CONFIRMED, Journal(journalFile, cipher).latest(id)!!.state)

        assertEquals(1, processor(executor).recover())
        val result = backend.results.single()
        assertEquals("SUCCEEDED", result.getString("status"))
        assertEquals("DET1AB2C3D", result.getJSONObject("evidence").getString("telebirrTxn"))
        assertEquals(1, executor.runs.get())
    }

    @Test
    fun `an executor that throws reports UNKNOWN because it may have run`() {
        val executor =
            CountingExecutor { _, done ->
                done()
                throw IllegalStateException("USSD session dropped after PIN")
            }
        val id = queue()
        processor(executor).step()
        assertEquals("UNKNOWN", backend.results.single().getString("status"))
        assertEquals(JournalState.REPORTED, Journal(journalFile, cipher).latest(id)!!.state)
    }
}
