package et.escrow.notify

import et.escrow.escrow.EscrowState
import et.escrow.escrow.EscrowTransitioned
import et.escrow.escrow.EscrowView
import jakarta.annotation.PreDestroy
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.event.TransactionPhase
import org.springframework.transaction.event.TransactionalEventListener
import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Tells the people in a deal what changed, by Web Push (docs/REDESIGN.md, C5): after each committed transition, the
 * parties who did not cause it get one short message in the language their browser subscribed with, linking to the
 * deal. Sending happens off the request thread; a full queue drops notifications rather than slowing anything down.
 */
@Component
class DealNotifier(
    private val subscriptions: PushSubscriptions,
    private val delivery: PushDelivery,
    private val json: JsonMapper,
) {
    private val sender = ThreadPoolExecutor(1, 2, 30, TimeUnit.SECONDS, ArrayBlockingQueue(500), ThreadPoolExecutor.DiscardPolicy())

    data class Message(
        val title: String,
        val body: String,
        val url: String,
    )

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    fun on(event: EscrowTransitioned) {
        val recipients = recipients(event)
        if (recipients.isEmpty()) return
        sender.execute {
            try {
                send(event.escrow, recipients)
            } catch (e: Exception) {
                log.warn("deal notification for {} failed: {}", event.escrow.id, e.javaClass.simpleName)
            }
        }
    }

    private fun send(
        escrow: EscrowView,
        recipients: Map<UUID, Role>,
    ) {
        for (subscription in subscriptions.forUsers(recipients.keys)) {
            val role = recipients.getValue(subscription.userId)
            val text = text(escrow, role, subscription.language) ?: continue
            val message = Message(escrow.description.take(80), text, "/escrow/?id=${escrow.id}")
            subscriptions.record(subscription, delivery.deliver(subscription, json.writeValueAsBytes(message)))
        }
    }

    enum class Role { BUYER, SELLER }

    /** The parties to tell: both, except whoever made the change. */
    internal fun recipients(event: EscrowTransitioned): Map<UUID, Role> =
        listOf(event.escrow.buyerId to Role.BUYER, event.escrow.sellerId to Role.SELLER)
            .filter { (actor, _) -> actor != event.actor }
            .mapNotNull { (actor, role) ->
                actor.removePrefix("user:").let { runCatching { UUID.fromString(it) }.getOrNull() }?.let {
                    it to
                        role
                }
            }.toMap()

    /** What [role] is told when [escrow] reaches its state, in [language]; null when that is no news to them. */
    internal fun text(
        escrow: EscrowView,
        role: Role,
        language: String,
    ): String? {
        val am = language == "am"
        val buyer = role == Role.BUYER
        val seller = escrow.settlement.sellerNet.toPlainString()
        return when (escrow.state) {
            EscrowState.AWAITING_DEPOSIT ->
                if (buyer) {
                    if (am) "ሁለታችሁም ተስማምታችኋል። የእርስዎ ተራ፦ ለኢስክሮው ይክፈሉ።" else "You both agreed. Your turn: pay into escrow."
                } else if (am) {
                    "ገዢው ተስማምቷል። ክፍያውን በመጠበቅ ላይ።"
                } else {
                    "Agreed. Waiting for the buyer's payment."
                }
            EscrowState.FUNDED ->
                if (buyer) {
                    if (am) "ክፍያዎ ተረጋግጧል። ገንዘቡ ተይዟል።" else "Payment confirmed. The money is held."
                } else if (am) {
                    "ገንዘቡ ተይዟል። ዕቃውን ያስረክቡ።"
                } else {
                    "The money is held. Deliver the item."
                }
            EscrowState.DEPOSIT_REVIEW ->
                if (buyer) (if (am) "ቡድናችን ክፍያዎን እያጣራ ነው።" else "Our team is checking your payment.") else null
            EscrowState.DELIVERED ->
                when {
                    !buyer -> null
                    am -> "ሻጩ ማስረከቡን አመልክቷል። ይፈትሹና ገንዘቡን ይልቀቁ።"
                    else -> "The seller says it is delivered. Check it, then release the money."
                }
            EscrowState.DISPUTED ->
                if (am) "ችግር ተነስቷል። ቡድናችን ያነጋግርዎታል።" else "A problem was reported. Our team will contact you."
            EscrowState.RELEASED ->
                if (buyer) {
                    if (am) "ተጠናቋል። ሻጩ ተከፍሏል።" else "Done. The seller was paid."
                } else if (am) {
                    "$seller ብር ተከፍልዎታል።"
                } else {
                    "You were paid $seller ETB."
                }
            EscrowState.REFUNDED ->
                if (buyer) (if (am) "ገንዘቡ ወደ ቴሌብርዎ ተመልሷል።" else "Refunded: the money is back on your Telebirr.") else null
            EscrowState.CANCELLED -> if (am) "ስምምነቱ ተሰርዟል።" else "The deal was cancelled."
            EscrowState.EXPIRED -> if (am) "በጊዜው ምንም ክፍያ ስላልደረሰ ስምምነቱ አልፎበታል።" else "Expired: no payment arrived in time."
            else -> null
        }
    }

    @PreDestroy
    fun stop() {
        sender.shutdown()
    }

    private companion object {
        val log = LoggerFactory.getLogger(DealNotifier::class.java)
    }
}
