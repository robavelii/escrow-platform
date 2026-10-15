package et.escrow.api

import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice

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
