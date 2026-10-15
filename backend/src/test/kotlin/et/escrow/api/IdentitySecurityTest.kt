package et.escrow.api

import et.escrow.TestcontainersConfiguration
import et.escrow.identity.TestTokens
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Who may call which API (roadmap 4.1): customers core-api, operators admin-api with a second factor, nobody else. */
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
@Import(TestcontainersConfiguration::class, TestTokens.Configuration::class)
class IdentitySecurityTest
    @Autowired
    constructor(
        @Value("\${local.server.port}") private val port: Int,
        private val jdbc: JdbcClient,
    ) {
        private val http = HttpClient.newHttpClient()
        private val json = JsonMapper()

        private fun get(
            path: String,
            token: String? = null,
        ): HttpResponse<String> {
            val request = HttpRequest.newBuilder(URI("http://localhost:$port$path"))
            token?.let { request.header("Authorization", "Bearer $it") }
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
        }

        private fun body(response: HttpResponse<String>): JsonNode = json.readTree(response.body())

        private fun problem(response: HttpResponse<String>) = body(response)["type"].asString()

        @Test
        fun `a customer reaches core-api and keeps one id for good`() {
            val subject = UUID.randomUUID().toString()
            val first = get("/v1/me", TestTokens.customer(subject))
            assertEquals(200, first.statusCode(), first.body())
            assertEquals(listOf("customer"), buildList { body(first)["roles"].forEach { add(it.asString()) } })
            val id = body(first)["userId"].asString()
            assertEquals(id, body(get("/v1/me", TestTokens.customer(subject)))["userId"].asString(), "the same person, the same id")
            assertNotEquals(id, body(get("/v1/me", TestTokens.customer()))["userId"].asString())
        }

        @Test
        @Tag("security")
        fun `without a valid token nothing is served`() {
            val none = get("/v1/me")
            assertEquals(401, none.statusCode())
            assertEquals("Bearer", none.headers().firstValue("WWW-Authenticate").orElse(null))
            assertEquals("urn:escrow:problem:unauthenticated", problem(none))

            for ((why, token) in listOf(
                "signed by someone else" to TestTokens.token(signedByUs = false),
                "another issuer" to TestTokens.token(issuer = "https://keycloak.test/realms/other"),
                "another audience" to TestTokens.token(audience = listOf("account")),
                "expired" to TestTokens.token(expiresIn = Duration.ofMinutes(-5)),
                "not a token" to "not.a.token",
            )) {
                val response = get("/v1/me", token)
                assertEquals(401, response.statusCode(), why)
                assertTrue(
                    response
                        .headers()
                        .firstValue("WWW-Authenticate")
                        .orElse("")
                        .contains("invalid_token"),
                    why,
                )
            }
        }

        @Test
        @Tag("security")
        fun `operators reach admin-api only with a second factor`() {
            val ok = get("/admin/v1/me", TestTokens.operator())
            assertEquals(200, ok.statusCode(), ok.body())
            assertEquals(true, body(ok)["mfa"].asBoolean())
            assertEquals(200, get("/admin/v1/me", TestTokens.operator(amr = listOf("pwd", "hwk"))).statusCode(), "a security key counts")

            val passwordOnly = get("/admin/v1/me", TestTokens.operator(amr = listOf("pwd")))
            assertEquals(401, passwordOnly.statusCode())
            assertEquals("urn:escrow:problem:mfa-required", problem(passwordOnly))
            assertTrue(
                passwordOnly
                    .headers()
                    .firstValue("WWW-Authenticate")
                    .orElse("")
                    .contains("insufficient_user_authentication"),
            )
        }

        @Test
        @Tag("security")
        fun `a token opens only the API its role and app are for`() {
            val cases =
                listOf(
                    Triple("/admin/v1/me", TestTokens.customer(), "a customer on admin-api"),
                    Triple("/v1/me", TestTokens.operator(), "an operator on core-api"),
                    Triple(
                        "/admin/v1/me",
                        TestTokens.token(roles = listOf("operator"), client = "escrow-web", amr = listOf("pwd", "otp")),
                        "an operator token from the customer app",
                    ),
                    Triple(
                        "/v1/me",
                        TestTokens.token(roles = listOf("customer"), client = "escrow-backoffice"),
                        "a customer token from the back-office",
                    ),
                    Triple("/v1/me", TestTokens.token(roles = emptyList()), "no role"),
                )
            for ((path, token, why) in cases) {
                val response = get(path, token)
                assertEquals(403, response.statusCode(), why)
                assertEquals("urn:escrow:problem:forbidden", problem(response), why)
            }
        }

        @Test
        fun `device routes and health probes keep their own rules, and anything else is closed`() {
            assertEquals(200, get("/actuator/health").statusCode())
            val challenge =
                http.send(
                    HttpRequest
                        .newBuilder(URI("http://localhost:$port/device/v1/enrolment/challenge"))
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
            assertEquals(200, challenge.statusCode(), "devices sign their requests instead of carrying tokens")
            assertEquals(401, get("/actuator/env").statusCode())
            assertEquals(401, get("/internal/anything", TestTokens.customer()).statusCode())
        }

        @Test
        fun `users are never changed or deleted`() {
            val id = UUID.fromString(body(get("/v1/me", TestTokens.customer()))["userId"].asString())
            assertFails { jdbc.sql("UPDATE users SET subject = 'someone-else' WHERE id = :id").param("id", id).update() }
            assertFails { jdbc.sql("DELETE FROM users WHERE id = :id").param("id", id).update() }
        }
    }
