package et.escrow.api

import et.escrow.escrow.EscrowNotFoundException
import et.escrow.escrow.IllegalTransitionException
import et.escrow.escrow.InvalidOfferException
import et.escrow.escrow.NotAPartyException
import et.escrow.escrow.OfferNotFoundException
import et.escrow.escrow.OfferNotOpenException
import et.escrow.escrow.OfferUnavailableException
import et.escrow.ops.AlertNotFoundException
import et.escrow.ops.ApprovalNotApplicableException
import et.escrow.ops.ApprovalNotFoundException
import et.escrow.ops.IllegalApprovalException
import et.escrow.ops.LimitExceededException
import et.escrow.ops.UnknownApprovalActionException
import et.escrow.payments.InvalidReferenceException
import et.escrow.payments.VerifierUnavailableException
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException

/** A refusal an endpoint throws: answered as an RFC 9457 problem with type `urn:escrow:problem:[type]`. */
class ApiProblem(
    val status: HttpStatus,
    val type: String,
    val detail: String,
    val extra: Map<String, Any> = emptyMap(),
) : RuntimeException(detail)

/** Turns refusals into problems, the one error format every spec declares. */
@RestControllerAdvice
class ApiProblems {
    @ExceptionHandler(ApiProblem::class)
    fun problem(e: ApiProblem) = respond(e.status, e.type, e.detail, e.extra)

    /** A body the operation does not take (bad JSON, a missing field, a value outside an enum). */
    @ExceptionHandler(HttpMessageNotReadableException::class)
    fun unreadable() = respond(HttpStatus.BAD_REQUEST, "malformed", "The request body is not what this operation takes.")

    /** A path or query value of the wrong type, e.g. an id that is not a UUID. */
    @ExceptionHandler(MethodArgumentTypeMismatchException::class)
    fun mistyped() = respond(HttpStatus.BAD_REQUEST, "malformed", "A value in the request is not of the right type.")

    // Domain refusals. Details are written here, never copied from the exception: those name internal actors.

    @ExceptionHandler(
        EscrowNotFoundException::class,
        OfferNotFoundException::class,
        ApprovalNotFoundException::class,
        AlertNotFoundException::class,
    )
    fun notFound() = respond(HttpStatus.NOT_FOUND, "not-found", "No such thing.")

    // Operators (admin-api) see the approval refusal as written: it names the requester, an operator like them.
    @ExceptionHandler(IllegalApprovalException::class)
    fun approvalRefused(e: IllegalApprovalException) =
        respond(
            HttpStatus.CONFLICT,
            if (e.message.orEmpty().contains("already")) "already-decided" else "same-operator",
            e.message ?: "Not possible for this approval.",
        )

    @ExceptionHandler(ApprovalNotApplicableException::class)
    fun approvalNotApplicable(e: ApprovalNotApplicableException) =
        respond(HttpStatus.CONFLICT, "approval-not-applicable", e.message ?: "The action no longer applies.")

    @ExceptionHandler(VerifierUnavailableException::class)
    fun noVerifier() = respond(HttpStatus.SERVICE_UNAVAILABLE, "verifier-unavailable", "No transaction verifier is configured.")

    @ExceptionHandler(UnknownApprovalActionException::class)
    fun unknownAction(e: UnknownApprovalActionException) =
        respond(
            HttpStatus.UNPROCESSABLE_CONTENT,
            "invalid-approval",
            e.message ?: "Unknown action.",
        )

    @ExceptionHandler(OfferUnavailableException::class)
    fun offerUnavailable() = respond(HttpStatus.NOT_FOUND, "offer-unavailable", "There is no open offer for this invite code.")

    @ExceptionHandler(OfferNotOpenException::class)
    fun offerClosed(e: OfferNotOpenException) = respond(HttpStatus.CONFLICT, "offer-closed", "The offer is ${e.status}, no longer open.")

    @ExceptionHandler(IllegalTransitionException::class)
    fun illegalTransition(e: IllegalTransitionException) =
        respond(HttpStatus.CONFLICT, "illegal-transition", "The escrow is ${e.from}; this is not possible now.")

    @ExceptionHandler(NotAPartyException::class)
    fun wrongParty() = respond(HttpStatus.CONFLICT, "wrong-party", "This step is for the other party.")

    @ExceptionHandler(InvalidOfferException::class)
    fun invalidTerms(e: InvalidOfferException) = respond(HttpStatus.UNPROCESSABLE_CONTENT, "invalid-terms", e.message ?: "Invalid terms.")

    @ExceptionHandler(LimitExceededException::class)
    fun limit() = respond(HttpStatus.UNPROCESSABLE_CONTENT, "limit-exceeded", "The amount is above what the platform accepts right now.")

    @ExceptionHandler(InvalidReferenceException::class)
    fun invalidReference(e: InvalidReferenceException) =
        respond(HttpStatus.UNPROCESSABLE_CONTENT, "invalid-reference", e.message ?: "No transaction reference found.")

    private fun respond(
        status: HttpStatus,
        type: String,
        detail: String,
        extra: Map<String, Any> = emptyMap(),
    ): ResponseEntity<Map<String, Any>> =
        ResponseEntity
            .status(status)
            .contentType(MediaType.APPLICATION_PROBLEM_JSON)
            .body(
                mapOf(
                    "type" to "urn:escrow:problem:$type",
                    "title" to type.replace('-', ' '),
                    "status" to status.value(),
                    "detail" to detail,
                ) +
                    extra,
            )
}
