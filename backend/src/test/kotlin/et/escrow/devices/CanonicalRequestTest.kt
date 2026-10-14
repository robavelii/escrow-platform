package et.escrow.devices

import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The canonical text of a signed device request, against the vectors the USSD Manager is tested with too. */
class CanonicalRequestTest {
    private val vectors = JsonMapper().readTree(File("../fixtures/device-api/canonical-requests.json")).toList()

    @Test
    @Tag("security")
    fun `the backend builds the same canonical text as the app, for every shared vector`() {
        assertTrue(vectors.size >= 4)
        for (vector in vectors) {
            val canonical =
                DeviceRequests.canonical(
                    vector["method"].asString(),
                    vector["path"].asString(),
                    vector["timestamp"].asString(),
                    vector["nonce"].asString(),
                    vector["body"].asString().toByteArray(Charsets.UTF_8),
                )
            assertEquals(vector["canonical"].asString(), canonical, vector["name"].asString())
        }
    }
}
