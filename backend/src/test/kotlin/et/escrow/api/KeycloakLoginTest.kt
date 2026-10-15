package et.escrow.api

import et.escrow.TestcontainersConfiguration
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.MountableFile
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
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
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The realm in `infra/keycloak/escrow-realm.json`, imported into a real Keycloak, against the API (roadmap 4.1): the
 * browser logins the apps will use (authorization code with PKCE), and what the API makes of their tokens.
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
                                "credentials" to listOf(mapOf("type" to "password", "value" to "pw-buyer", "temporary" to false)),
                            ),
                            mapOf(
                                "username" to "operator-$tag",
                                "enabled" to true,
                                "realmRoles" to listOf("operator"),
                                "credentials" to listOf(mapOf("type" to "password", "value" to "pw-operator", "temporary" to false), otp),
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

        /** The authorization code flow with PKCE, as the web app and the back-office run it, driven like a browser. */
        private fun login(
            client: String,
            redirect: String,
            username: String,
            password: String,
            otp: Boolean = false,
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
                vararg fields: Pair<String, String>,
            ): HttpResponse<String> {
                val action = Regex("action=\"([^\"]+)\"").find(page)!!.groupValues[1].replace("&amp;", "&")
                return send(
                    HttpRequest
                        .newBuilder(URI(action))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString(form(*fields))),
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
                    )
            var response = submit(send(HttpRequest.newBuilder(URI(authorize))).body(), "username" to username, "password" to password)
            if (otp && response.statusCode() == 200) response = submit(response.body(), "otp" to totp(TOTP_SECRET))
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

        @Test
        fun `realm logins give tokens the API accepts for exactly what each person may do`() {
            users()

            // A customer signs in to the web app: a customer token for core-api, and nothing more.
            val customer = assertNotNull(login(WEB, WEB_REDIRECT, "buyer-$tag", "pw-buyer") as? Login.Token)
            assertEquals(listOf("customer"), roles(customer.claims))
            assertEquals("escrow-api", customer.claims["aud"].asString())
            val me = api("/v1/me", customer.accessToken)
            assertEquals(200, me.statusCode(), me.body())
            assertEquals(403, api("/admin/v1/me", customer.accessToken).statusCode())

            // The back-office refuses anyone who is not an operator, before any second factor.
            val refused = login(BACKOFFICE, BACKOFFICE_REDIRECT, "buyer-$tag", "pw-buyer")
            assertTrue(refused is Login.Stopped && refused.page.contains("Access denied"), "a customer cannot sign in to the back-office")

            // An operator needs the second factor, and the token says so.
            val stopped = login(BACKOFFICE, BACKOFFICE_REDIRECT, "operator-$tag", "pw-operator", otp = false)
            assertTrue(stopped is Login.Stopped, "no back-office token without the OTP step")
            val operator = assertNotNull(login(BACKOFFICE, BACKOFFICE_REDIRECT, "operator-$tag", "pw-operator", otp = true) as? Login.Token)
            assertEquals(listOf("operator"), roles(operator.claims), "the back-office token carries the operator role only")
            assertTrue("otp" in amr(operator.claims))
            val admin = api("/admin/v1/me", operator.accessToken)
            assertEquals(200, admin.statusCode(), admin.body())
            assertEquals(true, json.readTree(admin.body())["mfa"].asBoolean())
            assertEquals(403, api("/v1/me", operator.accessToken).statusCode(), "an operator token is not a customer token")
        }

        companion object {
            private const val WEB = "escrow-web"
            private const val WEB_REDIRECT = "http://localhost:3000/callback"
            private const val BACKOFFICE = "escrow-backoffice"
            private const val BACKOFFICE_REDIRECT = "http://localhost:5173/callback"
            private const val TOTP_SECRET = "a-test-totp-secret-for-keycloak!"

            private val keycloak: GenericContainer<*> =
                GenericContainer("quay.io/keycloak/keycloak:26.3.5")
                    .withEnv("KC_BOOTSTRAP_ADMIN_USERNAME", "admin")
                    .withEnv("KC_BOOTSTRAP_ADMIN_PASSWORD", "admin")
                    .withCopyFileToContainer(
                        MountableFile.forHostPath(Path.of("../infra/keycloak/escrow-realm.json")),
                        "/opt/keycloak/data/import/escrow-realm.json",
                    ).withCommand("start-dev", "--import-realm")
                    .withExposedPorts(8080)
                    .waitingFor(Wait.forHttp("/realms/escrow/.well-known/openid-configuration").withStartupTimeout(Duration.ofMinutes(4)))

            private val base: String by lazy {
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
