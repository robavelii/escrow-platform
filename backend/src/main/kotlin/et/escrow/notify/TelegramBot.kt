package et.escrow.notify

import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.time.Duration

/**
 * The Escrow bot (docs/TELEGRAM.md): it opens the Mini App, and it is how Telegram customers get deal
 * notifications, since Web Push does not reach Telegram's webview.
 *
 * Off unless all three are set: `TELEGRAM_BOT_TOKEN` (the same bot whose token Keycloak checks launch data with),
 * `TELEGRAM_WEBHOOK_SECRET` (Telegram sends it with every update; nothing else may post to the webhook) and
 * `TELEGRAM_APP_URL` (the customer web app, https).
 */
@Component
class TelegramBot(
    @Value("\${telegram.bot.token:}") private val token: String,
    @param:Value("\${telegram.bot.webhook-secret:}") private val webhookSecret: String,
    @Value("\${telegram.app-url:}") appUrl: String,
    @param:Value("\${telegram.api-base:https://api.telegram.org}") private val apiBase: String,
    /** Whether to call setWebhook and friends at start; tests and secondary deployables turn it off. */
    @param:Value("\${telegram.bot.register:true}") private val registerOnStart: Boolean,
    private val json: JsonMapper,
) {
    val appUrl: String = appUrl.trimEnd('/')

    val enabled: Boolean =
        token.isNotBlank() && webhookSecret.length >= 16 && this.appUrl.startsWith("https://")

    private val http =
        HttpClient
            .newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build()

    enum class Sent { SENT, BLOCKED, FAILED }

    /** A button under a message that opens [path] of the web app inside Telegram. */
    data class AppButton(
        val text: String,
        val path: String,
    )

    /** Whether an update really came from Telegram: the secret set with setWebhook, compared in constant time. */
    fun genuine(secretHeader: String?): Boolean =
        enabled && secretHeader != null && MessageDigest.isEqual(secretHeader.toByteArray(), webhookSecret.toByteArray())

    fun send(
        chatId: Long,
        text: String,
        button: AppButton? = null,
    ): Sent {
        val body =
            buildMap {
                put("chat_id", chatId)
                put("text", text)
                put("link_preview_options", mapOf("is_disabled" to true))
                if (button != null) {
                    put(
                        "reply_markup",
                        mapOf(
                            "inline_keyboard" to
                                listOf(
                                    listOf(mapOf("text" to button.text, "web_app" to mapOf("url" to url(button.path)))),
                                ),
                        ),
                    )
                }
            }
        val status = call("sendMessage", body)
        return when (status) {
            in 200..299 -> Sent.SENT
            // Blocked, deactivated, or never started: Telegram will not deliver to them until they start the bot again.
            403 -> Sent.BLOCKED
            else -> Sent.FAILED
        }
    }

    fun url(path: String): String = appUrl + (if (path.startsWith("/")) path else "/$path")

    /** Calls a Bot API method; the status code, or 0 when Telegram could not be reached. Never logs the token. */
    fun call(
        method: String,
        body: Any,
    ): Int {
        if (!enabled) return 0
        return try {
            val request =
                HttpRequest
                    .newBuilder(URI("$apiBase/bot$token/$method"))
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)))
                    .build()
            val status = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()
            if (status !in 200..299 && status != 403) log.warn("telegram {}: HTTP {}", method, status)
            status
        } catch (e: Exception) {
            log.warn("telegram {}: {}", method, e.javaClass.simpleName)
            0
        }
    }

    internal fun tree(body: ByteArray): JsonNode? = runCatching { json.readTree(body) }.getOrNull()

    /** Points Telegram at the webhook and puts "Open Escrow" on the chat's menu button, once per start. */
    @EventListener(ApplicationReadyEvent::class)
    fun register() {
        if (!enabled || !registerOnStart) return
        val hook =
            call(
                "setWebhook",
                mapOf(
                    "url" to url("/telegram/webhook"),
                    "secret_token" to webhookSecret,
                    "allowed_updates" to listOf("message", "my_chat_member"),
                ),
            )
        val menu =
            call(
                "setChatMenuButton",
                mapOf(
                    "menu_button" to mapOf("type" to "web_app", "text" to "Escrow", "web_app" to mapOf("url" to url("/"))),
                ),
            )
        val commands = call("setMyCommands", mapOf("commands" to listOf(mapOf("command" to "start", "description" to "Open Escrow"))))
        log.info("telegram bot registered: webhook {}, menu button {}, commands {}", hook, menu, commands)
    }

    private companion object {
        val log = LoggerFactory.getLogger(TelegramBot::class.java)
    }
}

/** Who started the bot, in which language, and whether they still accept messages (V29). */
@Service
class TelegramChats(
    private val jdbc: JdbcClient,
) {
    @Transactional
    fun started(
        telegramId: Long,
        language: String,
    ) {
        jdbc
            .sql(
                """
                INSERT INTO telegram_chats (telegram_id, language) VALUES (:id, :language)
                ON CONFLICT (telegram_id) DO UPDATE SET language = EXCLUDED.language, started_at = now(), stopped_at = NULL
                """.trimIndent(),
            ).param("id", telegramId)
            .param("language", language)
            .update()
    }

    @Transactional
    fun stopped(telegramId: Long) {
        jdbc
            .sql(
                "UPDATE telegram_chats SET stopped_at = now() WHERE telegram_id = :id AND stopped_at IS NULL",
            ).param("id", telegramId)
            .update()
    }

    /** The language of each of [telegramIds] that can be messaged now; the others are left out. */
    @Transactional(readOnly = true)
    fun reachable(telegramIds: Collection<Long>): Map<Long, String> {
        if (telegramIds.isEmpty()) return emptyMap()
        return jdbc
            .sql("SELECT telegram_id, language FROM telegram_chats WHERE telegram_id IN (:ids) AND stopped_at IS NULL")
            .param("ids", telegramIds.toSet())
            .query { rs, _ -> rs.getLong("telegram_id") to rs.getString("language") }
            .list()
            .toMap()
    }
}

/**
 * Updates from Telegram (`POST /telegram/webhook`). Only two matter: a private message, usually `/start`, which records
 * the person and answers with a button that opens the Mini App (on the deal, for `/start <invite code>`); and the person
 * blocking or unblocking the bot. Everything else is acknowledged and ignored, so Telegram does not retry it.
 */
@RestController
class TelegramWebhook(
    private val bot: TelegramBot,
    private val chats: TelegramChats,
) {
    @PostMapping("/telegram/webhook")
    fun update(request: HttpServletRequest): ResponseEntity<Unit> {
        if (!bot.enabled) return ResponseEntity.notFound().build()
        if (!bot.genuine(
                request.getHeader("X-Telegram-Bot-Api-Secret-Token"),
            )
        ) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build()
        }
        val body = request.inputStream.readNBytes(MAX_UPDATE_BYTES)
        val update = bot.tree(body) ?: return ResponseEntity.ok().build()
        try {
            update["message"]?.let(::message)
            update["my_chat_member"]?.let(::membership)
        } catch (e: Exception) {
            // A malformed update or Telegram being slow must not make Telegram resend it for hours.
            log.warn("telegram update not handled: {}", e.javaClass.simpleName)
        }
        return ResponseEntity.ok().build()
    }

    private fun message(message: JsonNode) {
        if (message.path("chat").path("type").asString("") != "private") return
        val from = message.path("from")
        val id = from.path("id").asLong(0)
        if (id <= 0 || from.path("is_bot").asBoolean(false)) return
        val language = if (from.path("language_code").asString("").startsWith("am")) "am" else "en"
        chats.started(id, language)
        val text = message.path("text").asString("")
        val invite =
            START
                .matchEntire(text.trim())
                ?.groupValues
                ?.get(1)
                ?.takeIf { INVITE.matches(it) }
        val am = language == "am"
        val reply =
            when {
                invite != null && am -> "የስምምነት ግብዣ ደርሶዎታል። ለማየት ይክፈቱ።"
                invite != null -> "You have been invited to a deal. Open it to see the terms."
                am -> "እንኳን ወደ Escrow በደህና መጡ። በደህንነት ይግዙ፣ ይሽጡ፦ ዕቃው እስኪደርስ ገንዘቡ እኛ ጋር ይቆያል።"
                else -> "Welcome to Escrow. Buy and sell safely: the money waits with us until the item arrives."
            }
        val button =
            TelegramBot.AppButton(
                if (am) "Escrowን ይክፈቱ" else "Open Escrow",
                if (invite != null) "/join/?code=$invite" else "/",
            )
        if (bot.send(id, reply, button) == TelegramBot.Sent.BLOCKED) chats.stopped(id)
    }

    private fun membership(update: JsonNode) {
        if (update.path("chat").path("type").asString("") != "private") return
        val id = update.path("from").path("id").asLong(0)
        if (id <= 0) return
        when (update.path("new_chat_member").path("status").asString("")) {
            "kicked" -> chats.stopped(id)
            "member" ->
                chats.started(
                    id,
                    if (update
                            .path("from")
                            .path("language_code")
                            .asString("")
                            .startsWith("am")
                    ) {
                        "am"
                    } else {
                        "en"
                    },
                )
        }
    }

    private companion object {
        val log = LoggerFactory.getLogger(TelegramWebhook::class.java)
        const val MAX_UPDATE_BYTES = 64 * 1024

        /** `/start` or `/start <parameter>`, as Telegram sends a t.me/<bot>?start=<parameter> link. */
        val START = Regex("^/start(?:@\\w+)?(?:\\s+(\\S+))?$")

        /** An invite code as offers issue it. */
        val INVITE = Regex("^[A-Z0-9]{5}-[A-Z0-9]{5}$")
    }
}
