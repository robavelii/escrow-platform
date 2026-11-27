package et.escrow.api

import com.sun.net.httpserver.HttpServer
import et.escrow.TestcontainersConfiguration
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.Testcontainers
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.MountableFile
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.file.Path
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The realm in `infra/keycloak/escrow-realm.json`, imported into a real Keycloak with the customer sign-in providers
 * (identity/keycloak-phone-otp: phone and Telegram) and a fake AfroMessage, against the API (roadmap 4.1): the browser logins the apps use
 * (authorization code with PKCE), and what the API makes of their tokens.
 */
@Tag("keycloak")
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "admin.cloudflare-access.required=false",
        "audit.anchors.enabled=false",
        "ledger.snapshots.enabled=false",
        "escrow.timers.enabled=false",
        "payments.inbox.enabled=false",
        "payments.payouts.enabled=false",
        "payments.resolver.enabled=false",
    ],
)
@Import(TestcontainersConfiguration::class)
class KeycloakLoginTest
    @Autowired
    constructor(
        @Value("\${local.server.port}") private val port: Int,
    ) {
        private val http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
        private val json = JsonMapper()
        private val tag = UUID.randomUUID().toString().takeLast(8)

        /** The throwaway users' passwords, made up for each run of this test's own Keycloak. */
        private val buyerPassword = UUID.randomUUID().toString()
        private val operatorPassword = UUID.randomUUID().toString()

        private fun form(vararg fields: Pair<String, String>) =
            fields.joinToString("&") { (k, v) -> URLEncoder.encode(k, Charsets.UTF_8) + "=" + URLEncoder.encode(v, Charsets.UTF_8) }

        private fun adminToken(): String {
            val response =
                http.send(
                    HttpRequest
                        .newBuilder(URI("$base/realms/master/protocol/openid-connect/token"))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(
                            HttpRequest.BodyPublishers.ofString(
                                form("grant_type" to "password", "client_id" to "admin-cli", "username" to "admin", "password" to "admin"),
                            ),
                        ).build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
            return json.readTree(response.body())["access_token"].asString()
        }

        /** A customer with a password, and an operator with a password and a TOTP device. */
        private fun users() {
            val otp =
                mapOf(
                    "type" to "otp",
                    "userLabel" to "phone",
                    "secretData" to json.writeValueAsString(mapOf("value" to TOTP_SECRET)),
                    "credentialData" to
                        json.writeValueAsString(
                            mapOf("subType" to "totp", "digits" to 6, "counter" to 0, "period" to 30, "algorithm" to "HmacSHA1"),
                        ),
                )
            val body =
                mapOf(
                    "ifResourceExists" to "OVERWRITE",
                    "users" to
                        listOf(
                            mapOf(
                                "username" to "buyer-$tag",
                                "enabled" to true,
                                "realmRoles" to listOf("customer"),
                                "credentials" to listOf(mapOf("type" to "password", "value" to buyerPassword, "temporary" to false)),
                            ),
                            mapOf(
                                "username" to "operator-$tag",
                                "enabled" to true,
                                "realmRoles" to listOf("operator"),
                                "credentials" to
                                    listOf(
                                        mapOf("type" to "password", "value" to operatorPassword, "temporary" to false),
                                        otp,
                                    ),
                            ),
                        ),
                )
            val response =
                http.send(
                    HttpRequest
                        .newBuilder(URI("$base/admin/realms/escrow/partialImport"))
                        .header("Authorization", "Bearer ${adminToken()}")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                        .build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
            assertEquals(200, response.statusCode(), response.body())
        }

        /** What happened at the end of a browser login: a token, or the page Keycloak stopped on. */
        private sealed interface Login {
            data class Token(
                val accessToken: String,
                val claims: JsonNode,
            ) : Login

            data class Stopped(
                val status: Int,
                val page: String,
            ) : Login
        }

        /** What a person types on Keycloak's pages: given the first page and a way to submit a form, Keycloak's last answer. */
        private fun interface Steps {
            fun run(
                page: String,
                submit: (String, List<Pair<String, String>>) -> HttpResponse<String>,
            ): HttpResponse<String>
        }

        private fun password(
            username: String,
            password: String,
            otp: Boolean = false,
        ) = Steps { page, submit ->
            val response = submit(page, listOf("username" to username, "password" to password))
            if (otp && response.statusCode() == 200) submit(response.body(), listOf("otp" to totp(TOTP_SECRET))) else response
        }

        /** The phone sign-in: the number, then each code [codes] picks given the one the SMS carried. */
        private fun phone(
            number: String,
            codes: (sent: String) -> List<String> = { listOf(it) },
        ) = Steps { page, submit ->
            assertTrue(page.contains("name=\"phone\""), "the web app's sign-in asks for a phone number")
            val before = SMS.size
            var response = submit(page, listOf("phone" to number))
            if (SMS.size == before) return@Steps response
            val sent = Regex("\\b(\\d{6})\\b").find(SMS.last().second)!!.groupValues[1]
            for (code in codes(sent)) response = submit(response.body(), listOf("code" to code))
            response
        }

        /** The authorization code flow with PKCE, as the web app and the back-office run it, driven like a browser. */
        private fun login(
            client: String,
            redirect: String,
            steps: Steps,
            extra: List<Pair<String, String>> = emptyList(),
        ): Login {
            val cookies = mutableMapOf<String, String>()

            fun send(request: HttpRequest.Builder): HttpResponse<String> {
                if (cookies.isNotEmpty()) request.header("Cookie", cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
                val response = http.send(request.build(), HttpResponse.BodyHandlers.ofString())
                response.headers().allValues("Set-Cookie").forEach {
                    val (name, value) = it.substringBefore(';').split('=', limit = 2)
                    cookies[name] = value
                }
                return response
            }

            fun submit(
                page: String,
                fields: List<Pair<String, String>>,
            ): HttpResponse<String> {
                val action = Regex("action=\"([^\"]+)\"").find(page)!!.groupValues[1].replace("&amp;", "&")
                return send(
                    HttpRequest
                        .newBuilder(URI(action))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString(form(*fields.toTypedArray()))),
                )
            }

            val verifier = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))
            val challenge =
                Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
            val authorize =
                "$base/realms/escrow/protocol/openid-connect/auth?" +
                    form(
                        "client_id" to client,
                        "redirect_uri" to redirect,
                        "response_type" to "code",
                        "scope" to "openid",
                        "code_challenge" to challenge,
                        "code_challenge_method" to "S256",
                        *extra.toTypedArray(),
                    )
            // A login that needs no page (the Telegram Mini App) redirects straight back, or stops on an error page.
            val first = send(HttpRequest.newBuilder(URI(authorize)))
            val response = if (first.statusCode() == 302 || steps === noPages) first else steps.run(first.body(), ::submit)
            val location = response.headers().firstValue("Location").orElse(null)
            if (response.statusCode() != 302 || location == null || !location.startsWith(redirect)) {
                return Login.Stopped(response.statusCode(), response.body())
            }
            val code = Regex("[?&]code=([^&]+)").find(location)!!.groupValues[1]
            val tokens =
                send(
                    HttpRequest
                        .newBuilder(URI("$base/realms/escrow/protocol/openid-connect/token"))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(
                            HttpRequest.BodyPublishers.ofString(
                                form(
                                    "grant_type" to "authorization_code",
                                    "client_id" to client,
                                    "code" to code,
                                    "redirect_uri" to redirect,
                                    "code_verifier" to verifier,
                                ),
                            ),
                        ),
                )
            val accessToken = json.readTree(tokens.body())["access_token"].asString()
            return Login.Token(accessToken, json.readTree(Base64.getUrlDecoder().decode(accessToken.split('.')[1])))
        }

        private fun api(
            path: String,
            token: String,
        ) = http.send(
            HttpRequest.newBuilder(URI("http://localhost:$port$path")).header("Authorization", "Bearer $token").build(),
            HttpResponse.BodyHandlers.ofString(),
        )

        private fun roles(claims: JsonNode) = buildList { claims["realm_access"]["roles"].forEach { add(it.asString()) } }

        private fun amr(claims: JsonNode) = buildList { claims["amr"]?.forEach { add(it.asString()) } }

        private fun number() = "09${Random.nextInt(10_000_000, 99_999_999)}"

        @Test
        fun `customers sign in with their phone and an SMS code, and get an account on the first one`() {
            val number = number()
            val e164 = "+251" + number.drop(1)

            // A wrong code first: Keycloak stays on the code page and says so; then the right one signs in.
            val customer =
                assertNotNull(
                    login(
                        WEB,
                        WEB_REDIRECT,
                        phone(number) { sent -> listOf(if (sent == "000000") "111111" else "000000", sent) },
                    ) as? Login.Token,
                )
            assertEquals(e164, SMS.last().first, "the SMS went to the number, in E.164")
            assertTrue(SMS.last().second.contains("expires in 5 minutes"), SMS.last().second)
            assertEquals("Bearer test-afromessage-key", AFRO_AUTH.get())
            assertEquals(listOf("customer"), roles(customer.claims), "a new number becomes a customer")
            assertTrue("sms" in amr(customer.claims), "the token says how they signed in: ${amr(customer.claims)}")
            assertEquals(e164, customer.claims["phone_number"]?.asString(), customer.claims.toString())
            assertEquals(true, customer.claims["phone_number_verified"]?.asBoolean())
            val me = api("/v1/me", customer.accessToken)
            assertEquals(200, me.statusCode(), me.body())
            assertEquals(e164, json.readTree(me.body())["phoneNumber"].asString(), "the app can show who is signed in")

            // Asking for another code at once is refused, and sends nothing (the test realm waits 5 s between codes to a
            // number, a real one 60 s).
            val other = number()
            val sent = SMS.size
            val tooSoon =
                login(
                    WEB,
                    WEB_REDIRECT,
                    Steps { page, submit -> submit(submit(page, listOf("phone" to other)).body(), listOf("resend" to "")) },
                )
            assertTrue(tooSoon is Login.Stopped && tooSoon.page.contains("seconds before asking for another code"))
            assertEquals(sent + 1, SMS.size, "the first code went, the immediate second did not")
            Thread.sleep(5_100)

            // The same number typed another way is the same person, not a second account.
            val again = assertNotNull(login(WEB, WEB_REDIRECT, phone(e164)) as? Login.Token)
            assertEquals(customer.claims["sub"].asString(), again.claims["sub"].asString())

            // A wrong code is refused with a message, and no token comes of it.
            val wrong = login(WEB, WEB_REDIRECT, phone(number()) { sent -> listOf(sent.reversed().takeIf { it != sent } ?: "000001") })
            assertTrue(
                wrong is Login.Stopped && wrong.page.contains("That code is not right"),
                "a wrong code: ${(wrong as? Login.Stopped)?.status}",
            )

            // Not a mobile number: no SMS, and the form asks again.
            val before = SMS.size
            val notMobile = login(WEB, WEB_REDIRECT, phone("0111223344"))
            assertTrue(notMobile is Login.Stopped && notMobile.page.contains("Enter an Ethiopian mobile number"))
            assertEquals(before, SMS.size, "nothing is sent to a number that is not a mobile")
        }

        /** Launch data as Telegram signs it for the test bot (TelegramInitData), opened [age] ago. */
        private fun launchData(
            telegramId: Long,
            age: Duration = Duration.ofSeconds(5),
            token: String = BOT_TOKEN,
        ): String {
            val fields =
                sortedMapOf(
                    "auth_date" to (System.currentTimeMillis() / 1000 - age.seconds).toString(),
                    "query_id" to "AAH-test-$tag",
                    "user" to
                        """{"id":$telegramId,"first_name":"Hana","last_name":"Mekonnen","username":"hana_$tag","language_code":"am"}""",
                )
            val secret =
                Mac
                    .getInstance("HmacSHA256")
                    .apply {
                        init(SecretKeySpec("WebAppData".toByteArray(), "HmacSHA256"))
                    }.doFinal(token.toByteArray())
            val hash =
                Mac
                    .getInstance("HmacSHA256")
                    .apply { init(SecretKeySpec(secret, "HmacSHA256")) }
                    .doFinal(fields.entries.joinToString("\n") { "${it.key}=${it.value}" }.toByteArray())
                    .joinToString("") { "%02x".format(it) }
            return form(*fields.toList().toTypedArray(), "hash" to hash)
        }

        /** For logins that must show no form: whatever Keycloak answers first is the outcome. */
        private val noPages = Steps { _, _ -> error("not called: login() returns Keycloak's first answer for noPages") }

        @Test
        fun `customers in the Telegram Mini App sign in with Telegram's launch data alone`() {
            val telegramId = Random.nextLong(100_000_000, 999_999_999)

            val customer =
                assertNotNull(login(WEB, WEB_REDIRECT, noPages, listOf("tg_init_data" to launchData(telegramId))) as? Login.Token)
            assertEquals(listOf("customer"), roles(customer.claims), "a new Telegram account becomes a customer")
            assertTrue("telegram" in amr(customer.claims), "the token says how they signed in: ${amr(customer.claims)}")
            assertEquals(telegramId, customer.claims["telegram_id"]?.asLong(), customer.claims.toString())
            assertEquals("Hana Mekonnen", customer.claims["name"]?.asString())
            assertEquals(null, customer.claims["phone_number"], "no phone number: none was given")
            val me = api("/v1/me", customer.accessToken)
            assertEquals(200, me.statusCode(), me.body())

            // Opening the Mini App again (new launch data) is the same person.
            val again =
                assertNotNull(
                    login(
                        WEB,
                        WEB_REDIRECT,
                        noPages,
                        listOf("tg_init_data" to launchData(telegramId, Duration.ofSeconds(3))),
                    ) as? Login.Token,
                )
            assertEquals(customer.claims["sub"].asString(), again.claims["sub"].asString())

            // The same launch data cannot sign in twice: a copied link or a logged URL is worthless.
            val once = launchData(telegramId, Duration.ofSeconds(1))
            assertNotNull(login(WEB, WEB_REDIRECT, noPages, listOf("tg_init_data" to once)) as? Login.Token)
            val replayed = login(WEB, WEB_REDIRECT, noPages, listOf("tg_init_data" to once))
            assertTrue(replayed is Login.Stopped && replayed.page.contains("open it again from the bot"), "replayed: $replayed")

            // Data signed for another bot, or changed after signing, is refused; it never falls through to the phone form.
            val forged = login(WEB, WEB_REDIRECT, noPages, listOf("tg_init_data" to launchData(telegramId, token = BOT_TOKEN + "x")))
            assertTrue(forged is Login.Stopped && forged.page.contains("could not confirm your Telegram account"), "forged: $forged")
            val altered = launchData(telegramId).replace(telegramId.toString(), (telegramId + 1).toString())
            val changed = login(WEB, WEB_REDIRECT, noPages, listOf("tg_init_data" to altered))
            assertTrue(changed is Login.Stopped && changed.page.contains("could not confirm your Telegram account"))

            // Launch data from a Mini App opened long ago is refused with a reason the person can act on.
            val old = login(WEB, WEB_REDIRECT, noPages, listOf("tg_init_data" to launchData(telegramId, Duration.ofHours(2))))
            assertTrue(old is Login.Stopped && old.page.contains("open it again from the bot"), "expired: $old")

            // Outside Telegram nothing changes: the other test signs in by phone through this same flow.
        }

        @Test
        fun `realm logins give tokens the API accepts for exactly what each person may do`() {
            users()

            // A customer signs in to the web app by phone: a customer token for core-api, and nothing more.
            val customer = assertNotNull(login(WEB, WEB_REDIRECT, phone(number())) as? Login.Token)
            assertEquals(listOf("customer"), roles(customer.claims))
            assertEquals("escrow-api", customer.claims["aud"].asString())
            val me = api("/v1/me", customer.accessToken)
            assertEquals(200, me.statusCode(), me.body())
            assertEquals(403, api("/admin/v1/me", customer.accessToken).statusCode())

            // The back-office refuses anyone who is not an operator, before any second factor.
            val refused = login(BACKOFFICE, BACKOFFICE_REDIRECT, password("buyer-$tag", buyerPassword))
            assertTrue(refused is Login.Stopped && refused.page.contains("Access denied"), "a customer cannot sign in to the back-office")

            // An operator needs the second factor, and the token says so.
            val stopped = login(BACKOFFICE, BACKOFFICE_REDIRECT, password("operator-$tag", operatorPassword))
            assertTrue(stopped is Login.Stopped, "no back-office token without the OTP step")
            val operator =
                assertNotNull(
                    login(BACKOFFICE, BACKOFFICE_REDIRECT, password("operator-$tag", operatorPassword, otp = true)) as? Login.Token,
                )
            assertEquals(listOf("operator"), roles(operator.claims), "the back-office token carries the operator role only")
            assertTrue("otp" in amr(operator.claims))
            val admin = api("/admin/v1/me", operator.accessToken)
            assertEquals(200, admin.statusCode(), admin.body())
            assertEquals(true, json.readTree(admin.body())["mfa"].asBoolean())
            assertEquals("operator-$tag", json.readTree(admin.body())["username"].asString())
            assertEquals(403, api("/v1/me", operator.accessToken).statusCode(), "an operator token is not a customer token")
        }

        companion object {
            private const val WEB = "escrow-web"
            private const val WEB_REDIRECT = "http://localhost:3000/callback"
            private const val BACKOFFICE = "escrow-backoffice"
            private const val BACKOFFICE_REDIRECT = "http://localhost:5173/callback"
            private const val TOTP_SECRET = "a-test-totp-secret-for-keycloak!"

            /** The test Keycloak's bot token: made up, it belongs to no bot. */
            private const val BOT_TOKEN = "1234567890:AAH_keycloak-login-test-token_xyz"

            /** Every SMS the fake AfroMessage was asked to send: (to, message). */
            private val SMS = CopyOnWriteArrayList<Pair<String, String>>()
            private val AFRO_AUTH = AtomicReference<String>()

            /** AfroMessage's `GET /api/send`, as identity/keycloak-phone-otp calls it. */
            private val afroMessage: HttpServer by lazy {
                HttpServer.create(InetSocketAddress("0.0.0.0", 0), 0).apply {
                    createContext("/api/send") { exchange ->
                        val query =
                            exchange.requestURI.rawQuery.split('&').associate {
                                val (k, v) = it.split('=', limit = 2)
                                k to URLDecoder.decode(v, Charsets.UTF_8)
                            }
                        SMS += query.getValue("to") to query.getValue("message")
                        AFRO_AUTH.set(exchange.requestHeaders.getFirst("Authorization"))
                        val body = """{"acknowledge":"success","response":{"status":"Send"}}""".toByteArray()
                        exchange.sendResponseHeaders(200, body.size.toLong())
                        exchange.responseBody.use { it.write(body) }
                    }
                    start()
                }
            }

            private val base: String by lazy {
                val port = afroMessage.address.port
                Testcontainers.exposeHostPorts(port)
                val keycloak =
                    GenericContainer("quay.io/keycloak/keycloak:26.3.5")
                        .withEnv("KC_BOOTSTRAP_ADMIN_USERNAME", "admin")
                        .withEnv("KC_BOOTSTRAP_ADMIN_PASSWORD", "admin")
                        .withEnv("AFROMESSAGE_API_KEY", "test-afromessage-key")
                        .withEnv("TELEGRAM_BOT_TOKEN", BOT_TOKEN)
                        .withEnv("AFROMESSAGE_BASE_URL", "http://host.testcontainers.internal:$port/api/")
                        .withCopyFileToContainer(
                            MountableFile.forHostPath(Path.of("../infra/keycloak/escrow-realm.json")),
                            "/opt/keycloak/data/import/escrow-realm.json",
                        ).withCopyFileToContainer(
                            MountableFile.forHostPath(
                                Path.of(
                                    System.getProperty("keycloak.phone-otp-jar") ?: error("run with ./gradlew test"),
                                ),
                            ),
                            "/opt/keycloak/providers/escrow-phone-otp.jar",
                        ).withCommand("start-dev", "--import-realm", "--spi-authenticator--phone-otp--resend-after=5")
                        .withExposedPorts(8080)
                        .waitingFor(
                            Wait.forHttp("/realms/escrow/.well-known/openid-configuration").withStartupTimeout(Duration.ofMinutes(4)),
                        )
                keycloak.start()
                "http://${keycloak.host}:${keycloak.getMappedPort(8080)}"
            }

            @JvmStatic
            @DynamicPropertySource
            fun issuer(registry: DynamicPropertyRegistry) {
                registry.add("identity.issuer-uri") { "$base/realms/escrow" }
            }

            /** RFC 6238 TOTP, as Keycloak computes it: HMAC-SHA1 over the raw secret, 30 s steps, 6 digits. */
            fun totp(secret: String): String {
                val mac = Mac.getInstance("HmacSHA1").apply { init(SecretKeySpec(secret.toByteArray(), "HmacSHA1")) }
                val hash = mac.doFinal(ByteBuffer.allocate(8).putLong(System.currentTimeMillis() / 30_000).array())
                val offset = hash.last().toInt() and 0x0f
                val value = ByteBuffer.wrap(hash, offset, 4).int and 0x7fffffff
                return "%06d".format(value % 1_000_000)
            }
        }
    }
