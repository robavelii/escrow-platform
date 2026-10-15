package et.escrow.escrow

import et.escrow.audit.AuditTrail
import et.escrow.ops.Limits
import et.escrow.shared.Ids
import et.escrow.shared.Money
import org.springframework.beans.factory.annotation.Value
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.security.MessageDigest
import java.security.SecureRandom
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** Terms one party proposes; the other party is whoever claims the invite code. */
data class NewOffer(
    /** The creator's side of the deal. */
    val role: Party,
    val amount: Money,
    val feePayer: FeePayer,
    val description: String,
    val deliveryDeadline: Instant,
    val inspectionHours: Int,
    /** The creator's Telebirr number (`telebirr:09…`): where they are paid as seller, or refunded as buyer. */
    val destination: String,
)

enum class OfferStatus { OPEN, CLAIMED, WITHDRAWN, EXPIRED }

data class Offer(
    val id: UUID,
    val createdBy: String,
    val creatorRole: Party,
    val amount: Money,
    val feePayer: FeePayer,
    val description: String,
    val deliveryDeadline: Instant,
    val inspectionHours: Int,
    val expiresAt: Instant,
    val status: OfferStatus,
    val escrowId: UUID?,
)

/** A new offer, with the invite code to share. The code is shown this once: only its hash is stored. */
data class CreatedOffer(
    val offer: Offer,
    val inviteCode: String,
) {
    override fun toString() = "CreatedOffer(${offer.id})"
}

class InvalidOfferException(
    message: String,
) : EscrowException(message)

/** No open offer for this code, or not one this caller may claim. Deliberately says no more than that. */
class OfferUnavailableException : EscrowException("no open offer for this invite code")

/** The offer was already claimed, withdrawn or expired. */
class OfferNotOpenException(
    val status: OfferStatus,
) : EscrowException("the offer is $status, not open")

class OfferNotFoundException(
    id: UUID,
) : EscrowException("offer $id not found")

/**
 * Escrow offers (roadmap 4.3). Until customers sign in with their phone number (4.1 part 2), a party cannot be named
 * up front, so one side proposes the terms and shares a one-time invite code. Claiming it creates the agreement with
 * both parties, the creator having accepted their own terms; the claimant then accepts or cancels.
 */
@Service
class Offers(
    private val jdbc: JdbcClient,
    private val ids: Ids,
    private val escrows: EscrowService,
    private val limits: Limits,
    private val audit: AuditTrail,
    @param:Value("\${escrow.fee-bps:100}") private val feeBasisPoints: Int,
    @param:Value("\${escrow.terms-version:2026-10-v1}") private val termsVersion: String,
    @param:Value("\${escrow.offer-ttl:P7D}") private val offerTtl: Duration,
) {
    private val random = SecureRandom()

    @Transactional
    fun create(
        terms: NewOffer,
        actor: String,
        asOf: Instant = Instant.now(),
    ): CreatedOffer {
        if (!terms.amount.isPositive) throw InvalidOfferException("the amount must be positive")
        if (terms.description.isBlank() || terms.description.length > MAX_DESCRIPTION) {
            throw InvalidOfferException("the description must be 1 to $MAX_DESCRIPTION characters")
        }
        if (terms.inspectionHours !in 1..720) throw InvalidOfferException("the inspection window must be 1 to 720 hours")
        if (!terms.deliveryDeadline.isAfter(asOf)) throw InvalidOfferException("the delivery deadline must be in the future")
        if (!DESTINATION.matches(terms.destination)) throw InvalidOfferException("the destination must be a Telebirr number, telebirr:09…")
        limits.checkEscrowAmount(Settlement.of(terms.amount, feeBasisPoints, terms.feePayer).deposit)
        val code = inviteCode()
        val id = ids.next()
        jdbc
            .sql(
                """
                INSERT INTO escrow_offers (id, created_by, creator_role, amount, fee_payer, description, delivery_deadline,
                                           inspection_hours, creator_destination, invite_hash, expires_at, created_at)
                VALUES (:id, :actor, :role, :amount, :feePayer, :description, :deadline, :inspection, :destination, :hash,
                        :expires, :now)
                """.trimIndent(),
            ).param("id", id)
            .param("actor", actor)
            .param("role", terms.role.name)
            .param("amount", terms.amount.centimes)
            .param("feePayer", terms.feePayer.name)
            .param("description", terms.description)
            .param("deadline", Timestamp.from(terms.deliveryDeadline))
            .param("inspection", terms.inspectionHours)
            .param("destination", terms.destination)
            .param("hash", hash(code))
            .param("expires", Timestamp.from(asOf.plus(offerTtl)))
            .param("now", Timestamp.from(asOf))
            .update()
        audit.record(
            ENTITY,
            id.toString(),
            actor,
            "CREATED",
            after =
                mapOf(
                    "role" to terms.role.name,
                    "amount" to terms.amount.toPlainString(),
                ),
        )
        return CreatedOffer(find(id), code)
    }

    /**
     * Claims an open offer with its invite code: the agreement is created with the claimant as the other party, and the
     * creator's acceptance recorded. The claimant gives their own Telebirr number and must still accept.
     */
    @Transactional
    fun claim(
        inviteCode: String,
        destination: String,
        actor: String,
        asOf: Instant = Instant.now(),
    ): EscrowView {
        if (!DESTINATION.matches(destination)) throw InvalidOfferException("the destination must be a Telebirr number, telebirr:09…")
        val row =
            jdbc
                .sql("SELECT * FROM escrow_offers WHERE invite_hash = :hash FOR UPDATE")
                .param("hash", hash(normalise(inviteCode)))
                .query { rs, _ -> rs.toRow() }
                .optional()
                .orElse(null) ?: throw OfferUnavailableException()
        if (row.offer.status(asOf) != OfferStatus.OPEN || row.offer.createdBy == actor) throw OfferUnavailableException()
        val offer = row.offer
        val creatorIsBuyer = offer.creatorRole == Party.BUYER
        val escrow =
            escrows.create(
                NewAgreement(
                    buyerId = if (creatorIsBuyer) offer.createdBy else actor,
                    sellerId = if (creatorIsBuyer) actor else offer.createdBy,
                    amount = offer.amount,
                    feeBasisPoints = feeBasisPoints,
                    feePayer = offer.feePayer,
                    description = offer.description,
                    deliveryDeadline = offer.deliveryDeadline,
                    inspectionHours = offer.inspectionHours,
                    termsVersion = termsVersion,
                    payoutDestination = if (creatorIsBuyer) destination else row.creatorDestination,
                    refundDestination = if (creatorIsBuyer) row.creatorDestination else destination,
                ),
                offer.createdBy,
            )
        escrows.accept(escrow.id, offer.creatorRole, offer.createdBy)
        jdbc
            .sql("UPDATE escrow_offers SET claimed_by = :actor, claimed_at = :now, escrow_id = :escrow WHERE id = :id")
            .param("actor", actor)
            .param("now", Timestamp.from(asOf))
            .param("escrow", escrow.id)
            .param("id", offer.id)
            .update()
        audit.record(ENTITY, offer.id.toString(), actor, "CLAIMED", after = mapOf("escrowId" to escrow.id.toString()))
        return escrows.find(escrow.id)
    }

    /** The creator takes back an offer nobody has claimed yet. */
    @Transactional
    fun withdraw(
        id: UUID,
        actor: String,
        asOf: Instant = Instant.now(),
    ): Offer {
        val offer = lock(id)?.offer?.takeIf { it.createdBy == actor } ?: throw OfferNotFoundException(id)
        if (offer.status(asOf) != OfferStatus.OPEN) throw OfferNotOpenException(offer.status(asOf))
        jdbc
            .sql("UPDATE escrow_offers SET withdrawn_at = :now WHERE id = :id")
            .param("now", Timestamp.from(asOf))
            .param("id", id)
            .update()
        audit.record(ENTITY, id.toString(), actor, "WITHDRAWN")
        return find(id)
    }

    @Transactional(readOnly = true)
    fun createdBy(actor: String): List<Offer> =
        jdbc
            .sql("SELECT * FROM escrow_offers WHERE created_by = :actor ORDER BY created_at DESC, id DESC LIMIT 200")
            .param("actor", actor)
            .query { rs, _ -> rs.toRow().offer }
            .list()

    @Transactional(readOnly = true)
    fun find(id: UUID): Offer =
        jdbc
            .sql("SELECT * FROM escrow_offers WHERE id = :id")
            .param("id", id)
            .query { rs, _ -> rs.toRow().offer }
            .optional()
            .orElseThrow { OfferNotFoundException(id) }

    private fun lock(id: UUID): Row? =
        jdbc
            .sql("SELECT * FROM escrow_offers WHERE id = :id FOR UPDATE")
            .param("id", id)
            .query { rs, _ -> rs.toRow() }
            .optional()
            .orElse(null)

    /** Ten characters from an alphabet without look-alikes, shown as `XXXXX-XXXXX`: 50 bits, single use. */
    private fun inviteCode(): String {
        val chars = (1..CODE_LENGTH).map { ALPHABET[random.nextInt(ALPHABET.length)] }.joinToString("")
        return chars.substring(0, 5) + "-" + chars.substring(5)
    }

    private fun normalise(code: String) =
        code
            .uppercase()
            .filter { it in ALPHABET }
            .let { if (it.length == CODE_LENGTH) it.substring(0, 5) + "-" + it.substring(5) else it }

    private fun hash(code: String) = MessageDigest.getInstance("SHA-256").digest(code.toByteArray()).joinToString("") { "%02x".format(it) }

    private class Row(
        val offer: Offer,
        val creatorDestination: String,
    ) {
        override fun toString() = "Row(${offer.id})"
    }

    private fun Offer.status(asOf: Instant): OfferStatus =
        if (status == OfferStatus.OPEN && !expiresAt.isAfter(asOf)) OfferStatus.EXPIRED else status

    private fun ResultSet.toRow(): Row {
        val status =
            when {
                getTimestamp("claimed_at") != null -> OfferStatus.CLAIMED
                getTimestamp("withdrawn_at") != null -> OfferStatus.WITHDRAWN
                !getTimestamp("expires_at").toInstant().isAfter(Instant.now()) -> OfferStatus.EXPIRED
                else -> OfferStatus.OPEN
            }
        return Row(
            Offer(
                id = getObject("id", UUID::class.java),
                createdBy = getString("created_by"),
                creatorRole = Party.valueOf(getString("creator_role")),
                amount = Money.ofCentimes(getLong("amount")),
                feePayer = FeePayer.valueOf(getString("fee_payer")),
                description = getString("description"),
                deliveryDeadline = getTimestamp("delivery_deadline").toInstant(),
                inspectionHours = getInt("inspection_hours"),
                expiresAt = getTimestamp("expires_at").toInstant(),
                status = status,
                escrowId = getObject("escrow_id", UUID::class.java),
            ),
            getString("creator_destination"),
        )
    }

    companion object {
        const val ENTITY = "escrow_offer"
        private const val MAX_DESCRIPTION = 2000
        private const val CODE_LENGTH = 10
        private const val ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
        private val DESTINATION = Regex("^telebirr:(09\\d{8}|2519\\d{8})$")
    }
}
