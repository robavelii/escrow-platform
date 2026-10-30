package et.escrow.api

import et.escrow.api.contract.core.EscrowsApi
import et.escrow.api.contract.core.FundingApi
import et.escrow.api.contract.core.OffersApi
import et.escrow.api.contract.core.model.ClaimRequest
import et.escrow.api.contract.core.model.Counterparty
import et.escrow.api.contract.core.model.CreatedOffer
import et.escrow.api.contract.core.model.DepositClaim
import et.escrow.api.contract.core.model.DepositClaimList
import et.escrow.api.contract.core.model.DepositClaimRequest
import et.escrow.api.contract.core.model.DisputeRequest
import et.escrow.api.contract.core.model.Escrow
import et.escrow.api.contract.core.model.EscrowList
import et.escrow.api.contract.core.model.FeePayer
import et.escrow.api.contract.core.model.Funding
import et.escrow.api.contract.core.model.FundingDevice
import et.escrow.api.contract.core.model.FundingWallet
import et.escrow.api.contract.core.model.History
import et.escrow.api.contract.core.model.HistoryItemsInner
import et.escrow.api.contract.core.model.Offer
import et.escrow.api.contract.core.model.OfferList
import et.escrow.api.contract.core.model.OfferRequest
import et.escrow.api.contract.core.model.Role
import et.escrow.escrow.EscrowService
import et.escrow.escrow.EscrowState
import et.escrow.escrow.EscrowView
import et.escrow.escrow.NewOffer
import et.escrow.escrow.Offers
import et.escrow.escrow.Party
import et.escrow.escrow.TimerKind
import et.escrow.identity.CurrentUser
import et.escrow.identity.CurrentUsers
import et.escrow.identity.Profiles
import et.escrow.payments.ClaimStatus
import et.escrow.payments.DepositClaims
import et.escrow.payments.DeviceDepositUnavailableException
import et.escrow.payments.DeviceDeposits
import et.escrow.payments.TelebirrNumbers
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.RestController
import java.time.Instant
import java.util.UUID
import et.escrow.api.contract.core.model.Money as ApiMoney
import et.escrow.escrow.FeePayer as DomainFeePayer
import et.escrow.payments.DepositClaim as DomainDepositClaim
import et.escrow.shared.Money as DomainMoney

/**
 * core-api v1 (roadmap 4.3): offers, the escrow lifecycle and funding, for the signed-in customer. Every escrow is
 * looked up through [party], so a customer only ever reads or acts on escrows they are a party to; anyone else's
 * looks exactly like one that does not exist.
 */
@RestController
class EscrowEndpoints(
    private val users: CurrentUsers,
    private val escrows: EscrowService,
    private val offers: Offers,
    private val claims: DepositClaims,
    private val deviceDeposits: DeviceDeposits,
    private val profiles: Profiles,
) : OffersApi,
    EscrowsApi,
    FundingApi {
    // Offers -----------------------------------------------------------------------------------------------------------

    override fun createOffer(
        idempotencyKey: String,
        offerRequest: OfferRequest,
    ): ResponseEntity<CreatedOffer> {
        val user = users.current()
        val created =
            offers.create(
                NewOffer(
                    role = party(offerRequest.role),
                    amount = money(offerRequest.amount),
                    feePayer = DomainFeePayer.valueOf(offerRequest.feePayer.name),
                    description = offerRequest.description,
                    deliveryDeadline = offerRequest.deliveryDeadline,
                    inspectionHours = offerRequest.inspectionHours,
                    destination = offerRequest.destination,
                ),
                user.actor,
            )
        return ResponseEntity.status(HttpStatus.CREATED).body(CreatedOffer(offer(created.offer), created.inviteCode))
    }

    override fun listOffers(): ResponseEntity<OfferList> =
        ResponseEntity.ok(OfferList(offers.createdBy(users.current().actor).map(::offer)))

    override fun withdrawOffer(
        idempotencyKey: String,
        offerId: UUID,
    ): ResponseEntity<Offer> = ResponseEntity.ok(offer(offers.withdraw(offerId, users.current().actor)))

    override fun claimOffer(
        idempotencyKey: String,
        claimRequest: ClaimRequest,
    ): ResponseEntity<Escrow> {
        val user = users.current()
        val escrow = offers.claim(claimRequest.inviteCode, claimRequest.destination, user.actor)
        return ResponseEntity.status(HttpStatus.CREATED).body(view(escrow, user))
    }

    // Escrows ----------------------------------------------------------------------------------------------------------

    override fun listEscrows(): ResponseEntity<EscrowList> {
        val user = users.current()
        return ResponseEntity.ok(EscrowList(views(escrows.forParty(user.actor), user)))
    }

    override fun getEscrow(escrowId: UUID): ResponseEntity<Escrow> {
        val user = users.current()
        return ResponseEntity.ok(view(party(escrowId, user), user))
    }

    override fun getEscrowHistory(escrowId: UUID): ResponseEntity<History> {
        val user = users.current()
        val escrow = party(escrowId, user)
        val counterparty = if (escrow.buyerId == user.actor) escrow.sellerId else escrow.buyerId
        val items =
            escrows.history(escrowId).map { entry ->
                val by =
                    when (entry.actor) {
                        user.actor -> HistoryItemsInner.By.YOU
                        counterparty -> HistoryItemsInner.By.COUNTERPARTY
                        else -> HistoryItemsInner.By.PLATFORM
                    }
                HistoryItemsInner(entry.event, entry.state, by, entry.at)
            }
        return ResponseEntity.ok(History(items))
    }

    override fun acceptEscrow(
        idempotencyKey: String,
        escrowId: UUID,
    ): ResponseEntity<Escrow> {
        val user = users.current()
        val escrow = party(escrowId, user)
        return ResponseEntity.ok(view(escrows.accept(escrowId, roleOf(escrow, user), user.actor), user))
    }

    override fun cancelEscrow(
        idempotencyKey: String,
        escrowId: UUID,
    ): ResponseEntity<Escrow> {
        val user = users.current()
        party(escrowId, user)
        return ResponseEntity.ok(view(escrows.cancel(escrowId, user.actor), user))
    }

    override fun markDelivered(
        idempotencyKey: String,
        escrowId: UUID,
    ): ResponseEntity<Escrow> {
        val user = users.current()
        party(escrowId, user)
        return ResponseEntity.ok(view(escrows.markDelivered(escrowId, user.actor), user))
    }

    override fun confirmReceipt(
        idempotencyKey: String,
        escrowId: UUID,
    ): ResponseEntity<Escrow> {
        val user = users.current()
        party(escrowId, user)
        return ResponseEntity.ok(view(escrows.confirmReceipt(escrowId, user.actor), user))
    }

    override fun openDispute(
        idempotencyKey: String,
        escrowId: UUID,
        disputeRequest: DisputeRequest,
    ): ResponseEntity<Escrow> {
        val user = users.current()
        party(escrowId, user)
        return ResponseEntity.ok(view(escrows.openDispute(escrowId, user.actor, disputeRequest.reason.trim()), user))
    }

    // Funding ----------------------------------------------------------------------------------------------------------

    override fun getFunding(escrowId: UUID): ResponseEntity<Funding> {
        val user = users.current()
        val escrow = buyer(escrowId, user)
        if (escrow.state != EscrowState.AWAITING_DEPOSIT) {
            throw ApiProblem(HttpStatus.CONFLICT, "illegal-transition", "The escrow is ${escrow.state}; it is not waiting for a deposit.")
        }
        val wallet =
            deviceDeposits.wallet
                ?: throw ApiProblem(HttpStatus.CONFLICT, "no-wallet", "Deposits are not open: no receiving wallet is configured.")
        val device =
            try {
                deviceDeposits.instructions(escrowId).let { FundingDevice(money(it.amount), it.fromMsisdn) }
            } catch (e: DeviceDepositUnavailableException) {
                null
            }
        return ResponseEntity.ok(
            Funding(money(escrow.settlement.deposit), FundingWallet(TelebirrNumbers.local(wallet.msisdn), wallet.name), device),
        )
    }

    override fun submitDepositClaim(
        idempotencyKey: String,
        escrowId: UUID,
        depositClaimRequest: DepositClaimRequest,
    ): ResponseEntity<DepositClaim> {
        val user = users.current()
        buyer(escrowId, user)
        val receipt = claims.submit(escrowId, depositClaimRequest.reference, user.actor)
        val id =
            receipt.claimId
                ?: throw ApiProblem(HttpStatus.CONFLICT, "reference-already-claimed", "This transaction number has already been submitted.")
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(claim(claims.find(id)))
    }

    override fun listDepositClaims(escrowId: UUID): ResponseEntity<DepositClaimList> {
        val user = users.current()
        party(escrowId, user)
        return ResponseEntity.ok(DepositClaimList(claims.forEscrow(escrowId).map(::claim)))
    }

    // Mapping ----------------------------------------------------------------------------------------------------------

    /** The escrow, if [user] is a party to it; otherwise exactly as if it did not exist. */
    private fun party(
        escrowId: UUID,
        user: CurrentUser,
    ): EscrowView {
        val escrow = runCatching { escrows.find(escrowId) }.getOrNull()
        if (escrow == null || (escrow.buyerId != user.actor && escrow.sellerId != user.actor)) throw notFound()
        return escrow
    }

    private fun buyer(
        escrowId: UUID,
        user: CurrentUser,
    ): EscrowView {
        val escrow = party(escrowId, user)
        if (escrow.buyerId != user.actor) throw ApiProblem(HttpStatus.CONFLICT, "wrong-party", "Only the buyer pays the deposit.")
        return escrow
    }

    private fun notFound() = ApiProblem(HttpStatus.NOT_FOUND, "not-found", "No such escrow.")

    private fun roleOf(
        escrow: EscrowView,
        user: CurrentUser,
    ) = if (escrow.buyerId == user.actor) Party.BUYER else Party.SELLER

    private fun view(
        escrow: EscrowView,
        user: CurrentUser,
    ): Escrow = views(listOf(escrow), user).single()

    /** The escrows as [user] sees them, with each one's pending deadlines and the other party's profile. */
    private fun views(
        list: List<EscrowView>,
        user: CurrentUser,
    ): List<Escrow> {
        val deadlines = escrows.deadlines(list.map { it.id })
        val others = list.associate { it.id to userIdOf(if (it.buyerId == user.actor) it.sellerId else it.buyerId) }
        val profiles = this.profiles.ofUsers(others.values.filterNotNull())
        return list.map { escrow ->
            val profile = others[escrow.id]?.let(profiles::get)
            view(escrow, user, deadlines[escrow.id].orEmpty(), profile)
        }
    }

    private fun userIdOf(actor: String) = actor.removePrefix("user:").let { runCatching { UUID.fromString(it) }.getOrNull() }

    private fun view(
        escrow: EscrowView,
        user: CurrentUser,
        deadlines: Map<TimerKind, Instant>,
        counterpartyProfile: Profiles.Profile?,
    ): Escrow {
        val role = roleOf(escrow, user)
        val buyer = role == Party.BUYER
        val acceptedByBuyer = escrow.buyerAcceptedAt != null
        val acceptedBySeller = escrow.sellerAcceptedAt != null
        val counterparty = if (buyer) escrow.sellerId else escrow.buyerId
        return Escrow(
            id = escrow.id,
            reference = escrow.reference,
            state = Escrow.State.valueOf(escrow.state.name),
            role = if (buyer) Role.BUYER else Role.SELLER,
            amount = money(escrow.amount),
            fee = money(escrow.settlement.fee),
            feePayer = FeePayer.valueOf(escrow.feePayer.name),
            deposit = money(escrow.settlement.deposit),
            sellerReceives = money(escrow.settlement.sellerNet),
            description = escrow.description,
            deliveryDeadline = escrow.deliveryDeadline,
            inspectionHours = escrow.inspectionHours,
            acceptedByYou = if (buyer) acceptedByBuyer else acceptedBySeller,
            acceptedByCounterparty = if (buyer) acceptedBySeller else acceptedByBuyer,
            actions = actions(escrow.state, buyer, if (buyer) acceptedByBuyer else acceptedBySeller),
            counterpartyId = userIdOf(counterparty),
            counterparty =
                Counterparty(
                    name = counterpartyProfile?.displayName,
                    phone = Profiles.masked(counterpartyProfile?.phoneNumber),
                ),
            paymentDeadline = deadlines[TimerKind.DEPOSIT_DEADLINE].takeIf { escrow.state == EscrowState.AWAITING_DEPOSIT },
            inspectionEndsAt = deadlines[TimerKind.INSPECTION_DEADLINE].takeIf { escrow.state == EscrowState.DELIVERED },
        )
    }

    /** What the caller can do now, so apps never offer a step the state machine would refuse. */
    private fun actions(
        state: EscrowState,
        buyer: Boolean,
        accepted: Boolean,
    ): List<Escrow.Actions> =
        when (state) {
            EscrowState.DRAFT -> listOfNotNull(Escrow.Actions.ACCEPT.takeUnless { accepted }, Escrow.Actions.CANCEL)
            EscrowState.AWAITING_DEPOSIT -> listOfNotNull(Escrow.Actions.FUND.takeIf { buyer }, Escrow.Actions.CANCEL)
            EscrowState.FUNDED ->
                if (buyer) {
                    listOf(Escrow.Actions.CONFIRM_RECEIPT, Escrow.Actions.OPEN_DISPUTE)
                } else {
                    listOf(Escrow.Actions.MARK_DELIVERED, Escrow.Actions.OPEN_DISPUTE)
                }
            EscrowState.DELIVERED -> listOfNotNull(Escrow.Actions.CONFIRM_RECEIPT.takeIf { buyer }, Escrow.Actions.OPEN_DISPUTE)
            else -> emptyList()
        }

    private fun offer(offer: et.escrow.escrow.Offer) =
        Offer(
            id = offer.id,
            role = if (offer.creatorRole == Party.BUYER) Role.BUYER else Role.SELLER,
            amount = money(offer.amount),
            feePayer = FeePayer.valueOf(offer.feePayer.name),
            description = offer.description,
            deliveryDeadline = offer.deliveryDeadline,
            inspectionHours = offer.inspectionHours,
            expiresAt = offer.expiresAt,
            status = Offer.Status.valueOf(offer.status.name),
            escrowId = offer.escrowId,
        )

    private fun claim(claim: DomainDepositClaim) =
        DepositClaim(
            id = claim.id,
            status = DepositClaim.Status.valueOf(claim.status.name),
            submittedAt = claim.submittedAt,
            decision = claim.decision?.takeIf { claim.status != ClaimStatus.PENDING },
        )

    private fun party(role: Role) = if (role == Role.BUYER) Party.BUYER else Party.SELLER

    private fun money(money: DomainMoney) = ApiMoney(money.centimes.toString(), ApiMoney.Currency.ETB)

    private fun money(money: ApiMoney): DomainMoney {
        val centimes =
            money.minor.toLongOrNull() ?: throw ApiProblem(HttpStatus.BAD_REQUEST, "malformed", "The amount is not a number of centimes.")
        return DomainMoney.ofCentimes(centimes)
    }
}
