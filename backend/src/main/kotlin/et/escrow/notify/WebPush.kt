package et.escrow.notify

import et.escrow.shared.Ids
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID

/** One browser a customer turned deal notifications on in (V27). */
data class PushSubscription(
    val id: UUID,
    val userId: UUID,
    val endpoint: String,
    val p256dh: String,
    val auth: String,
    val language: String,
)

@Service
class PushSubscriptions(
    private val jdbc: JdbcClient,
    private val ids: Ids,
) {
    /** Saves [endpoint] for [userId]; a browser that subscribed before, as anyone, now notifies [userId] only. */
    @Transactional
    fun save(
        userId: UUID,
        endpoint: String,
        p256dh: String,
        auth: String,
        language: String,
    ) {
        jdbc
            .sql(
                """
                INSERT INTO push_subscriptions (id, user_id, endpoint, p256dh, auth, language)
                VALUES (:id, :user, :endpoint, :p256dh, :auth, :language)
                ON CONFLICT (endpoint) DO UPDATE SET user_id = EXCLUDED.user_id, p256dh = EXCLUDED.p256dh, auth = EXCLUDED.auth,
                                                     language = EXCLUDED.language, failures = 0
                """.trimIndent(),
            ).param("id", ids.next())
            .param("user", userId)
            .param("endpoint", endpoint)
            .param("p256dh", p256dh)
            .param("auth", auth)
            .param("language", language)
            .update()
    }

    @Transactional
    fun remove(
        userId: UUID,
        endpoint: String,
    ) {
        jdbc
            .sql("DELETE FROM push_subscriptions WHERE user_id = :user AND endpoint = :endpoint")
            .param("user", userId)
            .param("endpoint", endpoint)
            .update()
    }

    @Transactional(readOnly = true)
    fun forUsers(userIds: Collection<UUID>): List<PushSubscription> {
        if (userIds.isEmpty()) return emptyList()
        return jdbc
            .sql("SELECT * FROM push_subscriptions WHERE user_id IN (:users)")
            .param("users", userIds.toSet())
            .query { rs, _ ->
                PushSubscription(
                    rs.getObject("id", UUID::class.java),
                    rs.getObject("user_id", UUID::class.java),
                    rs.getString("endpoint"),
                    rs.getString("p256dh"),
                    rs.getString("auth"),
                    rs.getString("language"),
                )
            }.list()
    }

    /** Records how a delivery went: a subscription the push service no longer knows, or failing for good, is dropped. */
    @Transactional
    fun record(
        subscription: PushSubscription,
        result: PushResult,
    ) {
        val sql =
            when (result) {
                PushResult.SENT -> "UPDATE push_subscriptions SET last_sent_at = now(), failures = 0 WHERE id = :id"
                PushResult.GONE -> "DELETE FROM push_subscriptions WHERE id = :id"
                PushResult.FAILED -> "UPDATE push_subscriptions SET failures = failures + 1 WHERE id = :id"
            }
        jdbc.sql(sql).param("id", subscription.id).update()
        if (result == PushResult.FAILED) {
            jdbc.sql("DELETE FROM push_subscriptions WHERE id = :id AND failures >= $MAX_FAILURES").param("id", subscription.id).update()
        }
    }

    private companion object {
        const val MAX_FAILURES = 10
    }
}

enum class PushResult { SENT, GONE, FAILED }

/** Hands one encrypted message to a browser's push service. */
fun interface PushDelivery {
    fun deliver(
        subscription: PushSubscription,
        payload: ByteArray,
    ): PushResult
}

/**
 * Web Push (RFC 8030 with 8291 and 8292). Off until VAPID keys are configured (`PUSH_VAPID_PUBLIC_KEY`,
 * `PUSH_VAPID_PRIVATE_KEY`): then nothing is sent and customers are not offered notifications.
 *
 * Endpoints are only ever URLs at the known browser push services ([allowed]): a subscription is a URL the customer's
 * browser chose, and the server must not be made to call anything else.
 */
@Component
class WebPush(
    @Value("\${push.vapid.public-key:}") publicKey: String,
    @Value("\${push.vapid.private-key:}") privateKey: String,
    @Value("\${push.vapid.subject:mailto:support@escrow.et}") subject: String,
    @param:Value("\${push.allowed-hosts:fcm.googleapis.com,updates.push.services.mozilla.com,.push.apple.com,.notify.windows.com}")
    private val allowedHosts: List<String>,
) : PushDelivery {
    val vapid: Vapid? = if (publicKey.isBlank() || privateKey.isBlank()) null else Vapid(publicKey, privateKey, subject)

    private val http =
        HttpClient
            .newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build()

    /** Whether [endpoint] is at a push service this server sends to: https, and a listed host (`.x` matches any x subdomain). */
    fun allowed(endpoint: String): Boolean {
        val uri = runCatching { URI(endpoint) }.getOrNull() ?: return false
        if (uri.scheme != "https" || uri.userInfo != null || (uri.port != -1 && uri.port != 443)) return false
        val host = uri.host?.lowercase() ?: return false
        return allowedHosts.map(String::trim).any { if (it.startsWith(".")) host.endsWith(it) else host == it }
    }

    override fun deliver(
        subscription: PushSubscription,
        payload: ByteArray,
    ): PushResult {
        val vapid = vapid ?: return PushResult.FAILED
        if (!allowed(subscription.endpoint)) return PushResult.GONE
        val endpoint = URI(subscription.endpoint)
        val body = WebPushCrypto.encrypt(payload, fromBase64Url(subscription.p256dh), fromBase64Url(subscription.auth))
        val request =
            HttpRequest
                .newBuilder(endpoint)
                .timeout(Duration.ofSeconds(15))
                .header("TTL", TTL_SECONDS.toString())
                .header("Urgency", "high")
                .header("Content-Encoding", "aes128gcm")
                .header("Content-Type", "application/octet-stream")
                .header("Authorization", vapid.authorization(endpoint))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build()
        return try {
            val status = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()
            when {
                status in 200..299 -> PushResult.SENT
                status == 404 || status == 410 -> PushResult.GONE
                else -> PushResult.FAILED.also { log.warn("push service {} answered {}", endpoint.host, status) }
            }
        } catch (e: Exception) {
            log.warn("push to {} failed: {}", endpoint.host, e.javaClass.simpleName)
            PushResult.FAILED
        }
    }

    private companion object {
        /** A notification about a deal is no use a day late. */
        const val TTL_SECONDS = 24 * 3600
        val log = LoggerFactory.getLogger(WebPush::class.java)
    }
}
