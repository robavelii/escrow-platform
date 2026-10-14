package et.escrow.payments

import et.escrow.shared.Money
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.json.JsonMapper
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** A Telebirr SMS as a device reported it (DEVICE_API.md, `POST /events/sms`). Only the raw body is trusted. */
data class DeviceSmsReport(
    val deviceId: UUID,
    val dedupeKey: String,
    val sender: String,
    val receivedAt: Instant,
    val body: String,
    val timeSuspect: Boolean,
    val source: String,
) {
    /** Redacted: the body holds names, numbers and balances. */
    override fun toString() = "DeviceSmsReport($deviceId, $dedupeKey)"
}

data class DeviceSmsReceipt(
    /** ACCEPTED, DUPLICATE or CONFLICT from the inbox, or IGNORED when the body is not a Telebirr transaction SMS. */
    val status: String,
    /** The wallet balance a newly stored SMS states and when, if its own time is plausible: a reading for reconciliation. */
    val walletBalance: Pair<Money, Instant>?,
    /** What the backend parsed the SMS as; null when IGNORED. */
    val kind: TelebirrSmsKind? = null,
)

/**
 * Takes in Telebirr SMS reported by payment devices. The body is re-parsed here with [TelebirrSmsParser]; the device's
 * own parse, dedupe key and time judgement are not trusted. Each transaction is stored once in the [EventInbox] as
 * `telebirr.sms.credit|debit|balance`, for the deposit matcher and payout evidence. An SMS is a hint, never proof
 * that money arrived: funding also needs a matching balance delta.
 */
@Service
class TelebirrDeviceEvents(
    private val inbox: EventInbox,
    private val json: JsonMapper,
) {
    @Transactional
    fun receiveSms(report: DeviceSmsReport): DeviceSmsReceipt {
        val parsed = TelebirrSmsParser.parse(report.sender, report.body) ?: return DeviceSmsReceipt("IGNORED", null)
        val key = parsed.transactionId ?: ("sha256:" + sha256(report.body))
        // Only what makes the message: a live broadcast and an inbox re-scan of the same SMS differ in arrival time
        // and source, and must be a duplicate. A different body under the same transaction id is a conflict.
        val payload =
            json.writeValueAsString(
                mapOf(
                    "deviceId" to report.deviceId.toString(),
                    "sender" to report.sender.trim(),
                    "body" to report.body,
                ),
            )
        val receipt =
            inbox.receive(
                InboundEvent(
                    "device:${report.deviceId}",
                    key,
                    "telebirr.sms.${parsed.kind.name.lowercase()}",
                    payload,
                    signatureValid = true,
                ),
            )
        // A reading only from an SMS seen for the first time: a redelivery or re-scan says nothing new.
        val written = parsed.occurredAt?.toInstant()
        val balance =
            if (receipt.status == InboxStatus.ACCEPTED &&
                parsed.balance != null &&
                written != null &&
                plausible(written, report.receivedAt)
            ) {
                parsed.balance to written
            } else {
                null
            }
        return DeviceSmsReceipt(receipt.status.name, balance, parsed.kind)
    }

    /** The time in the body is within minutes of when the phone received it (one real SMS says the year 2611). */
    private fun plausible(
        written: Instant,
        received: Instant,
    ) = !written.isAfter(received.plus(Duration.ofMinutes(5))) && !written.isBefore(received.minus(Duration.ofMinutes(30)))

    private fun sha256(text: String) =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
}
