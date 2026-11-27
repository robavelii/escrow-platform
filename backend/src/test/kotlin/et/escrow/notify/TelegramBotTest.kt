package et.escrow.notify

import com.sun.net.httpserver.HttpServer
import et.escrow.TestcontainersConfiguration
import et.escrow.escrow.EscrowService
import et.escrow.escrow.FeePayer
import et.escrow.escrow.NewAgreement
import et.escrow.escrow.Party
import et.escrow.identity.TestTokens
import et.escrow.shared.Money
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val TOKEN = "123456:test-bot-token"
private const val SECRET = "test-webhook-secret-0123456789"

/** The Escrow bot end to end, against a fake Bot API: /start, blocking, and deal notifications to Telegram customers. */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "audit.anchors.enabled=false",
        "ledger.snapshots.enabled=false",
        "escrow.timers.enabled=false",
        "payments.inbox.enabled=false",
        "payments.payouts.enabled=false",
        "payments.resolver.enabled=false",
        "recon.enabled=false",
        "telegram.bot.token=$TOKEN",
        "telegram.bot.webhook-secret=$SECRET",
        "telegram.app-url=https://app.test/",
        "telegram.bot.register=false",
    ],
)
@Import(TestcontainersConfiguration::class, TestTokens.Configuration::class)
class TelegramBotTest
    @Autowired
    constructor(
        @Value("\${local.server.port}") private val port: Int,
        private val escrows: EscrowService,
        private val jdbc: JdbcClient,
    ) {
        private val http = HttpClient.newHttpClient()
        private val json = JsonMapper()

        private fun webhook(
            update: Any,
            secret: String? = SECRET,
        ): Int {
            val request =
                HttpRequest
                    .newBuilder(URI("http://localhost:$port/telegram/webhook"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(update)))
            if (secret != null) request.header("X-Telegram-Bot-Api-Secret-Token", secret)
            return http.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode()
        }

        private fun start(
            telegramId: Long,
            text: String = "/start",
            language: String = "en",
            chatType: String = "private",
        ) = mapOf(
            "update_id" to Random.nextInt(1, Int.MAX_VALUE),
            "message" to
                mapOf(
                    "message_id" to 1,
                    "from" to mapOf("id" to telegramId, "is_bot" to false, "first_name" to "Hana", "language_code" to language),
                    "chat" to mapOf("id" to telegramId, "type" to chatType),
                    "date" to Instant.now().epochSecond,
                    "text" to text,
                ),
        )

        private fun sentTo(telegramId: Long): List<JsonNode> = SENT.filter { it["chat_id"].asLong() == telegramId }

        private fun waitForSend(telegramId: Long): JsonNode {
            val deadline = System.currentTimeMillis() + 10_000
            while (sentTo(telegramId).isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(50)
            return sentTo(telegramId).single()
        }

        private fun button(message: JsonNode) = message["reply_markup"]["inline_keyboard"][0][0]

        private fun chat(telegramId: Long) =
            jdbc
                .sql("SELECT language, stopped_at IS NOT NULL AS stopped FROM telegram_chats WHERE telegram_id = :id")
                .param("id", telegramId)
                .query { rs, _ -> rs.getString("language") to rs.getBoolean("stopped") }
                .optional()
                .orElse(null)

        @Test
        fun `only Telegram, with the webhook secret, can post updates`() {
            val id = Random.nextLong(100_000_000, 999_999_999)
            assertEquals(401, webhook(start(id), secret = null))
            assertEquals(401, webhook(start(id), secret = "not-the-secret-at-all"))
            assertNull(chat(id), "nothing recorded")
            assertTrue(sentTo(id).isEmpty(), "nothing sent")
        }

        @Test
        fun `start opens the Mini App, on the invite when the link carried one`() {
            val id = Random.nextLong(100_000_000, 999_999_999)
            assertEquals(200, webhook(start(id, language = "am")))
            val welcome = sentTo(id).single()
            assertTrue(welcome["text"].asString().contains("Escrow"))
            assertEquals("https://app.test/", button(welcome)["web_app"]["url"].asString())
            assertEquals("am" to false, chat(id), "the language their Telegram reported")

            val other = Random.nextLong(100_000_000, 999_999_999)
            assertEquals(200, webhook(start(other, "/start K7QXM-2M9PA")))
            assertEquals("https://app.test/join/?code=K7QXM-2M9PA", button(sentTo(other).single())["web_app"]["url"].asString())

            val sneaky = Random.nextLong(100_000_000, 999_999_999)
            assertEquals(200, webhook(start(sneaky, "/start javascript:alert(1)")))
            assertEquals("https://app.test/", button(sentTo(sneaky).single())["web_app"]["url"].asString(), "only invite codes")

            val group = Random.nextLong(100_000_000, 999_999_999)
            assertEquals(200, webhook(start(group, chatType = "group")))
            assertTrue(sentTo(group).isEmpty(), "groups are ignored")
            assertEquals(200, webhook(mapOf("update_id" to 1, "edited_message" to mapOf("text" to "x"))), "other updates are acknowledged")
        }

        @Test
        fun `Telegram customers are told what changed by the bot, until they block it`() {
            val buyerTelegram = Random.nextLong(100_000_000, 999_999_999)
            val buyer = TestTokens.customer(telegramId = buyerTelegram, name = "Hana Mekonnen")
            val seller = TestTokens.customer()
            val buyerId = me(buyer)
            val sellerId = me(seller)
            assertEquals(200, webhook(start(buyerTelegram)))
            SENT.removeIf { it["chat_id"].asLong() == buyerTelegram }

            val escrow = escrow(buyerId, sellerId, "Telegram lamp")
            escrows.cancel(escrow, "user:$sellerId")
            val message = waitForSend(buyerTelegram)
            assertEquals("Telegram lamp\nThe deal was cancelled.", message["text"].asString())
            assertEquals("https://app.test/escrow/?id=$escrow", button(message)["web_app"]["url"].asString())

            // They block the bot: Telegram says so, and nothing more is sent.
            assertEquals(
                200,
                webhook(
                    mapOf(
                        "update_id" to 2,
                        "my_chat_member" to
                            mapOf(
                                "chat" to mapOf("id" to buyerTelegram, "type" to "private"),
                                "from" to mapOf("id" to buyerTelegram, "is_bot" to false),
                                "new_chat_member" to mapOf("status" to "kicked"),
                            ),
                    ),
                ),
            )
            assertEquals("en" to true, chat(buyerTelegram))
            SENT.removeIf { it["chat_id"].asLong() == buyerTelegram }
            escrows.cancel(escrow(buyerId, sellerId, "Second lamp"), "user:$sellerId")
            Thread.sleep(1_000)
            assertTrue(sentTo(buyerTelegram).isEmpty(), "a blocked bot sends nothing")
        }

        @Test
        fun `a refusal from Telegram stops further messages`() {
            val telegramId = BLOCKED_BY_TELEGRAM
            val buyer = TestTokens.customer(telegramId = telegramId)
            val buyerId = me(buyer)
            val sellerId = me(TestTokens.customer())
            jdbc.sql("INSERT INTO telegram_chats (telegram_id) VALUES (:id) ON CONFLICT DO NOTHING").param("id", telegramId).update()
            escrows.cancel(escrow(buyerId, sellerId, "Blocked lamp"), "user:$sellerId")
            val deadline = System.currentTimeMillis() + 10_000
            while (chat(telegramId)?.second != true && System.currentTimeMillis() < deadline) Thread.sleep(50)
            assertEquals(true, assertNotNull(chat(telegramId)).second, "a 403 from Telegram marks the chat stopped")
        }

        private fun me(token: String): String {
            val response =
                http.send(
                    HttpRequest.newBuilder(URI("http://localhost:$port/v1/me")).header("Authorization", "Bearer $token").build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
            assertEquals(200, response.statusCode(), response.body())
            return json.readTree(response.body())["userId"].asString()
        }

        private fun escrow(
            buyerId: String,
            sellerId: String,
            description: String,
        ): UUID {
            val escrow =
                escrows.create(
                    NewAgreement(
                        buyerId = "user:$buyerId",
                        sellerId = "user:$sellerId",
                        amount = Money.parse("40.00"),
                        feeBasisPoints = 100,
                        feePayer = FeePayer.SELLER,
                        description = description,
                        deliveryDeadline = Instant.now().plus(3, ChronoUnit.DAYS),
                        inspectionHours = 48,
                        termsVersion = "test",
                        payoutDestination = "telebirr:0911111111",
                        refundDestination = "telebirr:0922222222",
                    ),
                    "user:$sellerId",
                )
            escrows.accept(escrow.id, Party.SELLER, "user:$sellerId")
            return escrow.id
        }

        companion object {
            /** A chat the fake Bot API refuses with 403, as Telegram does for someone who blocked the bot. */
            const val BLOCKED_BY_TELEGRAM = 777_000_001L

            /** Every sendMessage the fake Bot API received. */
            val SENT = CopyOnWriteArrayList<JsonNode>()

            private val telegram: HttpServer by lazy {
                val mapper = JsonMapper()
                HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                    createContext("/bot$TOKEN/") { exchange ->
                        val body = mapper.readTree(exchange.requestBody.readAllBytes())
                        val method = exchange.requestURI.path.substringAfterLast('/')
                        val blocked = method == "sendMessage" && body["chat_id"].asLong() == BLOCKED_BY_TELEGRAM
                        if (method == "sendMessage" && !blocked) SENT.add(body)
                        val reply = if (blocked) """{"ok":false,"error_code":403}""" else """{"ok":true,"result":{}}"""
                        exchange.sendResponseHeaders(if (blocked) 403 else 200, reply.length.toLong())
                        exchange.responseBody.use { it.write(reply.toByteArray()) }
                    }
                    start()
                }
            }

            @JvmStatic
            @DynamicPropertySource
            fun api(registry: DynamicPropertyRegistry) {
                registry.add("telegram.api-base") { "http://127.0.0.1:${telegram.address.port}" }
            }
        }
    }
