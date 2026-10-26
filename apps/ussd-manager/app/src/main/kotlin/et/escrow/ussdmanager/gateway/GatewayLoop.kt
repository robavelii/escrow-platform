package et.escrow.ussdmanager.gateway

import et.escrow.ussdmanager.api.DeviceApi
import et.escrow.ussdmanager.api.RequestSigner
import et.escrow.ussdmanager.command.CommandProcessor
import et.escrow.ussdmanager.command.Step
import et.escrow.ussdmanager.command.TicketManager
import et.escrow.ussdmanager.sms.SmsKind
import et.escrow.ussdmanager.sms.SmsUploader
import et.escrow.ussdmanager.ussd.BalanceChecker
import et.escrow.ussdmanager.ussd.MenuScriptStore
import java.io.IOException
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * One enrolled phone's work, one [tick] at a time, all on one thread so that no two USSD sessions ever overlap
 * (DEVICE_API.md):
 *
 * 1. **Integrity** is re-checked every [integrityEvery]. A denial is reported once (`events/integrity-failed`, which
 *    quarantines the device) and stops the loop for good: nothing runs on a phone that failed.
 * 2. **SMS** waiting in the outbox is posted.
 * 3. **Balance**: right after a credit SMS reached the backend, and at least every [balanceEvery], a `*127#` balance
 *    check is posted, so a deposit has a "before" and an "after" (device deposits fund only on a balance delta).
 * 4. **Menu script**: fetched when there is none and every [scriptEvery]; the store installs only a newer signed one.
 * 5. **Commands**: one long poll, and the command it brings, through the [CommandProcessor]'s journal.
 */
class GatewayLoop(
    private val api: DeviceApi,
    private val signer: RequestSigner,
    private val tickets: TicketManager,
    private val processor: CommandProcessor,
    private val uploader: SmsUploader,
    private val scripts: MenuScriptStore,
    private val balances: BalanceChecker,
    /** Null when the integrity gate allows this phone, otherwise why it does not. */
    private val integrity: () -> String?,
    private val clock: Clock = Clock.systemUTC(),
    private val integrityEvery: Duration = Duration.ofMinutes(15),
    private val balanceEvery: Duration = Duration.ofMinutes(15),
    private val scriptEvery: Duration = Duration.ofHours(1),
) {
    sealed interface Tick {
        /** Integrity failed: the loop does nothing ever again in this process. */
        data class Stopped(
            val reason: String,
        ) : Tick

        /** No ticket could be had (the backend is unreachable, or refuses this phone): wait before the next tick. */
        data object NoTicket : Tick

        data class Ran(
            val step: Step,
            val smsSent: Int,
            val balance: String?,
        ) : Tick
    }

    @Volatile var stoppedBecause: String? = null
        private set

    @Volatile var lastTickAt: Instant? = null
        private set

    private var integrityAt: Instant? = null
    private var balanceAt: Instant? = null
    private var scriptAt: Instant? = null

    /** Settles what a previous run left unreported. Call once before ticking. */
    fun recover(): Int = processor.recover()

    fun tick(): Tick {
        stoppedBecause?.let { return Tick.Stopped(it) }
        val now = clock.instant()
        lastTickAt = now
        if (due(integrityAt, integrityEvery, now)) {
            integrity()?.let { reason ->
                stoppedBecause = reason
                try {
                    api.reportIntegrityFailure(signer, reason)
                } catch (e: IOException) {
                    // The backend also quarantines a device that stops attesting; reporting is best effort.
                }
                return Tick.Stopped(reason)
            }
            integrityAt = now
        }

        val sent =
            try {
                uploader.uploadAll()
            } catch (e: IOException) {
                emptyList()
            }

        var balance: String? = null
        if (sent.any { it.parsed.kind == SmsKind.CREDIT } || due(balanceAt, balanceEvery, now)) {
            balanceAt = now
            balance = balances.check()
            if (balance != null) {
                try {
                    api.balanceEvent(signer, balance, clock.instant(), "USSD")
                } catch (e: IOException) {
                    balanceAt = null
                }
            }
        }

        if (scripts.current() == null || due(scriptAt, scriptEvery, now)) {
            val ticket = tickets.current() ?: return Tick.NoTicket
            try {
                scripts.install(api.menuScript(signer, ticket))
                scriptAt = now
            } catch (e: IOException) {
                // Retried on the next tick.
            } catch (e: RuntimeException) {
                // Not newer than the installed one, or not signed by the command key: keep what is installed.
                scriptAt = now
            }
        }

        val step = processor.step()
        return if (step == Step.NoTicket) Tick.NoTicket else Tick.Ran(step, sent.size, balance)
    }

    private fun due(
        last: Instant?,
        every: Duration,
        now: Instant,
    ) = last == null || !now.isBefore(last.plus(every))
}
