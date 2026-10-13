package et.escrow.ussdmanager.command

import et.escrow.ussdmanager.api.AttestResult
import et.escrow.ussdmanager.api.DeviceApi
import et.escrow.ussdmanager.api.RequestSigner
import et.escrow.ussdmanager.api.Ticket
import et.escrow.ussdmanager.device.Attestor
import java.time.Clock
import java.time.Duration

/**
 * Keeps a current integrity ticket. A ticket is refreshed by re-attesting when less than [refreshMargin] remains.
 * When the backend fails an attestation, the device is quarantined and the manager locks: it hands out no ticket again
 * in this process, so no command can run. Without a ticket nothing executes.
 */
class TicketManager(
    private val api: DeviceApi,
    private val signer: RequestSigner,
    private val attestor: Attestor,
    private val clock: Clock = Clock.systemUTC(),
    private val refreshMargin: Duration = Duration.ofMinutes(3),
) {
    @Volatile private var ticket: Ticket? = null

    /** Why the manager locked, or null while it is not locked. */
    @Volatile var lockedBecause: String? = null
        private set

    /** Starts from the ticket enrolment returned. */
    fun seed(initial: Ticket) {
        ticket = initial
    }

    /** A ticket with at least [refreshMargin] left, refreshing it if needed; null when none can be had. */
    @Synchronized
    fun current(): Ticket? {
        if (lockedBecause != null) return null
        ticket?.takeIf { clock.instant().plus(refreshMargin).isBefore(it.expiresAt) }?.let { return it }
        return refresh()
    }

    /** The backend refused the ticket we hold (revoked or expired early). */
    @Synchronized
    fun invalidate() {
        ticket = null
    }

    private fun refresh(): Ticket? {
        ticket = null
        val challenge = api.attestationChallenge(signer)
        val chain = attestor.attest(challenge.nonce)
        return when (val result = api.attest(signer, challenge.id, chain, signer.signNonce(challenge.nonce))) {
            is AttestResult.Passed -> result.ticket.also { ticket = it }
            is AttestResult.Failed -> {
                lockedBecause = "attestation failed: ${result.failure}"
                null
            }
            AttestResult.Quarantined -> null
            is AttestResult.Refused -> null
        }
    }
}
