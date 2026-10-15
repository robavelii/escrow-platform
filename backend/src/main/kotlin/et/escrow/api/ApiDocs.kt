package et.escrow.api

import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.core.io.ClassPathResource
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RestController

/**
 * Serves the hand-written specs (`api/openapi`) for Swagger UI, where API docs are switched on (local and staging).
 * Only the specs listed in `api.docs.specs`; anything else is a 404.
 */
@RestController
@ConditionalOnProperty(name = ["api.docs.enabled"], havingValue = "true")
class ApiDocs(
    @Value("\${api.docs.specs:core-api,device-api}") specs: String,
) {
    private val served =
        specs
            .split(',')
            .map(String::trim)
            .filter(String::isNotEmpty)
            .toSet()

    @GetMapping("/docs/openapi/{name}.yaml")
    fun spec(
        @PathVariable name: String,
    ): ResponseEntity<ByteArray> {
        if (name !in served) return ResponseEntity.notFound().build()
        val resource = ClassPathResource("openapi/$name.yaml")
        if (!resource.exists()) return ResponseEntity.notFound().build()
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("application/yaml")).body(resource.contentAsByteArray)
    }
}
