package et.escrow

import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration::class)
class ApplicationSmokeTest(
    @Value("\${local.server.port}") private val port: Int,
) {
    private val http = HttpClient.newHttpClient()

    private fun get(path: String): HttpResponse<String> =
        http.send(HttpRequest.newBuilder(URI("http://localhost:$port$path")).build(), HttpResponse.BodyHandlers.ofString())

    @Test
    fun `starts against PostgreSQL and reports healthy`() {
        val response = get("/actuator/health")
        assertEquals(200, response.statusCode())
        assertTrue(response.body().contains("\"status\":\"UP\""), response.body())
    }

    @Test
    fun `does not expose sensitive actuator endpoints`() {
        // Not exposed, and closed to callers before routing: refused without a token, never served.
        assertEquals(401, get("/actuator/env").statusCode())
        assertEquals(401, get("/actuator/beans").statusCode())
    }
}
