package et.escrow.api

import jakarta.servlet.FilterChain
import jakarta.servlet.ReadListener
import jakarta.servlet.ServletInputStream
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletRequestWrapper
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.TransactionException
import org.springframework.transaction.TransactionStatus
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.util.unit.DataSize
import org.springframework.web.filter.OncePerRequestFilter
import org.springframework.web.util.ContentCachingResponseWrapper
import tools.jackson.databind.json.JsonMapper
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import java.lang.reflect.UndeclaredThrowableException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant

/**
 * Makes every mutating API request (POST, PUT, PATCH, DELETE under one of the path prefixes) idempotent by its `Idempotency-Key`
 * header, following draft-ietf-httpapi-idempotency-key-header.
 *
 * The whole request runs in ONE database transaction that the endpoint's services join:
 * - the key is claimed first with a transaction-scoped advisory lock, so a concurrent request with the same key waits;
 * - a key already used for the same request replays the stored response (`Idempotent-Replayed: true`) without running
 *   the endpoint again; a key used for a different request is rejected with 422;
 * - a 2xx response is stored and commits together with the request's effect. Any other outcome rolls everything back,
 *   so a failed request leaves no trace and can be retried with the same key.
 *
 * Keys are scoped to the authenticated caller and kept for [retention].
 */
@Component
class IdempotencyFilter(
    private val tx: TransactionTemplate,
    private val jdbc: JdbcClient,
    private val json: JsonMapper,
    @Value("\${api.idempotency.path-prefixes:/v1/,/admin/v1/}") pathPrefixes: String,
    @param:Value("\${api.idempotency.retention:PT24H}") private val retention: Duration,
    @param:Value("\${api.idempotency.max-body:1MB}") private val maxBody: DataSize,
) : OncePerRequestFilter() {
    private val pathPrefixes = pathPrefixes.split(',').map(String::trim).filter(String::isNotEmpty)

    override fun shouldNotFilter(request: HttpServletRequest): Boolean {
        val path = request.requestURI.removePrefix(request.contextPath)
        return request.method !in MUTATING || pathPrefixes.none { path.startsWith(it) }
    }

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        chain: FilterChain,
    ) {
        val key = request.getHeader(HEADER)
        if (key == null) return problem(response, 400, "idempotency-key-missing", "Mutating requests need an $HEADER header.")
        if (!KEY.matches(
                key,
            )
        ) {
            return problem(response, 400, "idempotency-key-invalid", "$HEADER must be 1 to 255 visible ASCII characters.")
        }
        val body = request.inputStream.readNBytes(maxBody.toBytes().toInt() + 1)
        if (body.size > maxBody.toBytes()) return problem(response, 413, "request-too-large", "The request body is too large.")

        val scope = request.userPrincipal?.name ?: ANONYMOUS
        val hash = requestHash(request, body)
        val buffered = ContentCachingResponseWrapper(response)
        val committed =
            try {
                tx.execute { status -> handle(CachedBodyRequest(request, body), buffered, chain, scope, key, hash, status) }
            } catch (e: TransactionException) {
                log.error("request with idempotency key could not be committed", e)
                false
            } catch (e: UndeclaredThrowableException) {
                // The endpoint failed with a checked exception (e.g. ServletException); it is rolled back. Rethrow it as is.
                throw e.undeclaredThrowable
            }
        if (committed == false) {
            buffered.reset()
            return problem(response, 500, "not-committed", "The request could not be completed. It had no effect and can be retried.")
        }
        buffered.copyBodyToResponse()
    }

    /** Runs inside the request transaction. Returns false only when a 2xx response could not be committed. */
    private fun handle(
        request: HttpServletRequest,
        response: ContentCachingResponseWrapper,
        chain: FilterChain,
        scope: String,
        key: String,
        hash: String,
        status: TransactionStatus,
    ): Boolean {
        jdbc
            .sql("SELECT pg_advisory_xact_lock(:lock)")
            .param("lock", lockId(scope, key))
            .query()
            .singleValue()
        val stored =
            jdbc
                .sql(
                    """
                    SELECT request_hash, response_status, response_content_type, response_body, expires_at
                    FROM api_idempotency_keys WHERE scope = :scope AND idempotency_key = :key
                    """.trimIndent(),
                ).param("scope", scope)
                .param("key", key)
                .query { rs, _ ->
                    Stored(
                        rs.getString(1),
                        rs.getInt(2),
                        rs.getString(3),
                        rs.getBytes(4),
                        rs.getTimestamp(5).toInstant(),
                    )
                }.optional()
                .orElse(null)
        if (stored != null && stored.expiresAt > Instant.now()) {
            if (stored.requestHash != hash) {
                problem(response, 422, "idempotency-key-reused", "This $HEADER was already used for a different request.")
            } else {
                response.status = stored.status
                stored.contentType?.let { response.contentType = it }
                response.setHeader(REPLAYED, "true")
                response.outputStream.write(stored.body)
            }
            return true
        }
        if (stored != null) {
            jdbc
                .sql("DELETE FROM api_idempotency_keys WHERE scope = :scope AND idempotency_key = :key")
                .param("scope", scope)
                .param("key", key)
                .update()
        }

        chain.doFilter(request, response)

        if (response.status !in 200..299) {
            status.setRollbackOnly()
            return true
        }
        jdbc
            .sql(
                """
                INSERT INTO api_idempotency_keys (scope, idempotency_key, request_hash, response_status, response_content_type,
                                                  response_body, expires_at)
                VALUES (:scope, :key, :hash, :status, :contentType, :body, :expiresAt)
                """.trimIndent(),
            ).param("scope", scope)
            .param("key", key)
            .param("hash", hash)
            .param("status", response.status)
            .param("contentType", response.contentType)
            .param("body", response.contentAsByteArray)
            .param("expiresAt", Timestamp.from(Instant.now().plus(retention)))
            .update()
        return true
    }

    /** Method, path, query and body: the same key with any of them changed is a different request. */
    private fun requestHash(
        request: HttpServletRequest,
        body: ByteArray,
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update("${request.method}\n${request.requestURI}\n${request.queryString.orEmpty()}\n".toByteArray())
        digest.update(body)
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** A 64-bit advisory lock ID for the key. A collision between different keys only makes one wait for the other. */
    private fun lockId(
        scope: String,
        key: String,
    ): Long = ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest("$scope\u0000$key".toByteArray())).long

    private fun problem(
        response: HttpServletResponse,
        status: Int,
        type: String,
        detail: String,
    ) = writeProblem(json, response, status, type, detail)

    private class Stored(
        val requestHash: String,
        val status: Int,
        val contentType: String?,
        val body: ByteArray,
        val expiresAt: Instant,
    )

    companion object {
        const val HEADER = "Idempotency-Key"
        const val REPLAYED = "Idempotent-Replayed"

        /** Scope for requests without an authenticated caller. Authentication (roadmap 4.1) supplies a real one. */
        const val ANONYMOUS = "anonymous"

        private val MUTATING = setOf("POST", "PUT", "PATCH", "DELETE")
        private val KEY = Regex("^[!-~]{1,255}$")
        private val log = LoggerFactory.getLogger(IdempotencyFilter::class.java)
    }
}

/** Writes an RFC 9457 problem response with a stable `type`. */
internal fun writeProblem(
    json: JsonMapper,
    response: HttpServletResponse,
    status: Int,
    type: String,
    detail: String,
) {
    response.status = status
    response.contentType = "application/problem+json"
    response.outputStream.write(
        json.writeValueAsBytes(
            mapOf(
                "type" to "urn:escrow:problem:$type",
                "title" to type.replace('-', ' '),
                "status" to status,
                "detail" to detail,
            ),
        ),
    )
}

/** Replays a body that was already read, so it can be both hashed and handed to the endpoint. */
internal class CachedBodyRequest(
    request: HttpServletRequest,
    private val body: ByteArray,
) : HttpServletRequestWrapper(request) {
    override fun getInputStream(): ServletInputStream {
        val stream = ByteArrayInputStream(body)
        return object : ServletInputStream() {
            override fun read() = stream.read()

            override fun read(
                b: ByteArray,
                off: Int,
                len: Int,
            ) = stream.read(b, off, len)

            override fun isFinished() = stream.available() == 0

            override fun isReady() = true

            override fun setReadListener(listener: ReadListener) = throw UnsupportedOperationException()
        }
    }

    override fun getReader() = BufferedReader(InputStreamReader(inputStream, characterEncoding ?: Charsets.UTF_8.name()))

    override fun getContentLength() = body.size

    override fun getContentLengthLong() = body.size.toLong()
}

/** Deletes stored responses once they have expired. */
@Component
@ConditionalOnProperty(prefix = "api.idempotency.cleanup", name = ["enabled"], havingValue = "true", matchIfMissing = true)
class IdempotencyKeyCleanupJob(
    private val jdbc: JdbcClient,
) {
    @Scheduled(
        fixedDelayString = "\${api.idempotency.cleanup.interval:PT1H}",
        initialDelayString = "\${api.idempotency.cleanup.initial-delay:PT5M}",
    )
    fun run(): Int {
        val deleted = jdbc.sql("DELETE FROM api_idempotency_keys WHERE expires_at < now()").update()
        if (deleted > 0) log.info("deleted {} expired idempotency keys", deleted)
        return deleted
    }

    private companion object {
        val log = LoggerFactory.getLogger(IdempotencyKeyCleanupJob::class.java)
    }
}
