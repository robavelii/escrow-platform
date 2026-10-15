package et.escrow.api

import et.escrow.TestcontainersConfiguration
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.core.io.ClassPathResource
import org.springframework.test.context.ActiveProfiles
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping
import org.yaml.snakeyaml.Yaml
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private val SPECS = listOf("core-api", "admin-api", "device-api")
private val API_PREFIXES = listOf("/v1/", "/admin/v1/", "/device/v1/")
private val METHODS = setOf("get", "put", "post", "delete", "patch")

/** The APIs are exactly their specs (roadmap 4.2): no route without an operation, no operation without a route. */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "audit.anchors.enabled=false",
        "ledger.snapshots.enabled=false",
        "escrow.timers.enabled=false",
        "payments.inbox.enabled=false",
        "payments.payouts.enabled=false",
        "payments.resolver.enabled=false",
    ],
)
@Import(TestcontainersConfiguration::class)
class ApiContractTest
    @Autowired
    constructor(
        @Value("\${local.server.port}") private val port: Int,
        @Qualifier("requestMappingHandlerMapping") private val mappings: RequestMappingHandlerMapping,
    ) {
        private val http = HttpClient.newHttpClient()

        private fun specOperations(): Set<String> =
            SPECS
                .flatMap { name ->
                    val spec: Map<String, Any> = Yaml().load(ClassPathResource("openapi/$name.yaml").inputStream)

                    @Suppress("UNCHECKED_CAST")
                    val paths = spec["paths"] as Map<String, Map<String, Any>>
                    paths.flatMap { (path, item) -> item.keys.filter { it in METHODS }.map { "${it.uppercase()} $path" } }
                }.toSet()

        private fun servedOperations(): Set<String> =
            mappings.handlerMethods.keys
                .flatMap { info ->
                    info.pathPatternsCondition!!.patternValues.filter { path -> API_PREFIXES.any { path.startsWith(it) } }.flatMap { path ->
                        info.methodsCondition.methods.map { "$it $path" }
                    }
                }.toSet()

        @Test
        fun `every API route is an operation in a spec, and every operation is served`() {
            val specified = specOperations()
            val served = servedOperations()
            assertTrue(specified.isNotEmpty())
            assertEquals(emptySet(), served - specified, "routes no spec describes")
            assertEquals(emptySet(), specified - served, "operations no controller serves")
        }

        @Test
        fun `every API route is implemented from a generated contract interface`() {
            for ((info, method) in mappings.handlerMethods) {
                val paths = info.pathPatternsCondition!!.patternValues
                if (paths.none { path -> API_PREFIXES.any { path.startsWith(it) } }) continue
                val contract =
                    method.beanType.interfaces.firstOrNull { api ->
                        api.packageName.startsWith("et.escrow.api.contract.") &&
                            api.methods.any { it.name == method.method.name && it.parameterCount == method.method.parameterCount }
                    }
                assertTrue(contract != null, "${method.beanType.simpleName}.${method.method.name} is not from a contract interface")
            }
        }

        @Test
        fun `a body the operation does not take is a malformed problem`() {
            val response =
                http.send(
                    HttpRequest
                        .newBuilder(URI("http://localhost:$port/device/v1/enrolment"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("""{"challengeId":"not-a-uuid"}"""))
                        .build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
            assertEquals(400, response.statusCode())
            assertEquals("application/problem+json", response.headers().firstValue("Content-Type").orElse(""))
            assertEquals("urn:escrow:problem:malformed", JsonMapper().readTree(response.body())["type"].asString())
        }

        @Test
        fun `API docs are off unless a profile switches them on`() {
            for (path in listOf("/docs/openapi/core-api.yaml", "/swagger-ui/index.html")) {
                val response =
                    http.send(
                        HttpRequest.newBuilder(URI("http://localhost:$port$path")).build(),
                        HttpResponse.BodyHandlers.ofString(),
                    )
                assertEquals(404, response.statusCode(), path)
            }
        }
    }

/** Staging shows Swagger UI over the hand-written core and device specs, and never the admin spec. */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "audit.anchors.enabled=false",
        "ledger.snapshots.enabled=false",
        "escrow.timers.enabled=false",
        "payments.inbox.enabled=false",
        "payments.payouts.enabled=false",
        "payments.resolver.enabled=false",
    ],
)
@ActiveProfiles("staging")
@Import(TestcontainersConfiguration::class)
class ApiDocsTest
    @Autowired
    constructor(
        @Value("\${local.server.port}") private val port: Int,
    ) {
        private val http = HttpClient.newHttpClient()

        private fun get(path: String) =
            http.send(HttpRequest.newBuilder(URI("http://localhost:$port$path")).build(), HttpResponse.BodyHandlers.ofString())

        @Test
        fun `staging serves the core and device specs and Swagger UI, but not the admin spec`() {
            val core = get("/docs/openapi/core-api.yaml")
            assertEquals(200, core.statusCode())
            assertTrue(core.body().startsWith("openapi: 3.1.0"), "the hand-written spec, as committed")
            assertEquals(200, get("/docs/openapi/device-api.yaml").statusCode())
            assertEquals(404, get("/docs/openapi/admin-api.yaml").statusCode(), "admin docs live only on the admin-api deployable")
            assertEquals(200, get("/swagger-ui/index.html").statusCode())
            val config = get("/v3/api-docs/swagger-config")
            assertEquals(200, config.statusCode())
            assertTrue("/docs/openapi/core-api.yaml" in config.body())
            assertEquals(401, get("/v3/api-docs").statusCode(), "no spec scanned from code is served")
        }
    }
