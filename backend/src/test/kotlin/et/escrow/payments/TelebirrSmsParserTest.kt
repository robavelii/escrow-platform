package et.escrow.payments

import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.File
import java.time.OffsetDateTime
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The backend's parser against the same redacted fixtures as the USSD Manager's (fixtures/telebirr-sms). */
class TelebirrSmsParserTest {
    private val fixtures: List<JsonNode> = JsonMapper().readTree(File("../fixtures/telebirr-sms/fixtures.json")).toList()

    private val fields: Map<String, (TelebirrSms) -> Any?> =
        mapOf(
            "amount" to { it.amount?.toPlainString() },
            "balance" to { it.balance?.toPlainString() },
            "other_balance" to { it.otherBalance?.toPlainString() },
            "transaction_id" to { it.transactionId },
            "counterparty_name" to { it.counterpartyName },
            "counterparty_phone" to { it.counterpartyPhone },
            "service_fee" to { it.serviceFee?.toPlainString() },
            "vat" to { it.vat?.toPlainString() },
            "occurred_at" to { it.occurredAt },
        )

    @Test
    fun `the fixture set is the one the app is tested against`() {
        assertEquals(81, fixtures.size)
        assertEquals(
            mapOf("credit" to 28, "debit" to 31, "balance" to 10, "ignore" to 12),
            fixtures
                .groupingBy {
                    it["kind"].asString()
                }.eachCount(),
        )
    }

    @Test
    fun `every fixture parses to exactly its expected fields`() {
        val failures = mutableListOf<String>()
        for (fixture in fixtures) {
            val id = fixture["id"].asString()
            val parsed = TelebirrSmsParser.parse(fixture["sender"].asString(), fixture["body"].asString())
            val kind = fixture["kind"].asString()
            if (kind == "ignore") {
                if (parsed != null) failures += "$id: expected no event"
                continue
            }
            if (parsed == null) {
                failures += "$id: not parsed"
                continue
            }
            if (parsed.kind.name.lowercase() != kind) failures += "$id: kind ${parsed.kind}, expected $kind"
            val expected = fixture["expected"]
            for ((field, read) in fields) {
                val actual = read(parsed)
                val wanted = expected[field]?.asString()?.ifEmpty { null }
                val matches =
                    when {
                        wanted == null -> actual == null
                        field == "occurred_at" -> actual == OffsetDateTime.parse(wanted)
                        else -> actual == wanted
                    }
                // Fixture values are synthetic, so they can be shown.
                if (!matches) failures += "$id.$field: got $actual, expected $wanted"
            }
        }
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }

    @Test
    fun `only Telebirr's transaction sender is accepted`() {
        val credit = fixtures.first { it["id"].asString() == "credit_p2p_01" }["body"].asString()
        assertNotNull(TelebirrSmsParser.parse("127", credit))
        for (sender in listOf("telebirr", "+251127", "1270", "", "CBE")) assertNull(TelebirrSmsParser.parse(sender, credit), sender)
    }
}
