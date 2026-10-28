package et.escrow.ussdmanager.sms

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import java.io.File
import java.time.OffsetDateTime
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Every redacted fixture in fixtures/telebirr-sms must parse to exactly its expected fields, and nothing else. */
class TelebirrSmsParserTest {
    private val fixtures: List<JSONObject> =
        JSONArray(File(System.getProperty("telebirr.fixtures") ?: error("telebirr.fixtures is not set")).readText()).let { array ->
            (0 until array.length()).map(array::getJSONObject)
        }

    private val fields: Map<String, (TelebirrSms) -> Any?> =
        mapOf(
            "amount" to { it.amount },
            "balance" to { it.balance },
            "other_balance" to { it.otherBalance },
            "transaction_id" to { it.transactionId },
            "counterparty_name" to { it.counterpartyName },
            "counterparty_phone" to { it.counterpartyPhone },
            "service_fee" to { it.serviceFee },
            "vat" to { it.vat },
            "occurred_at" to { it.occurredAt },
        )

    @Test
    fun `the fixture set is the one documented`() {
        assertEquals(81, fixtures.size)
        val kinds = fixtures.groupingBy { it.getString("kind") }.eachCount()
        assertEquals(mapOf("credit" to 28, "debit" to 31, "balance" to 10, "ignore" to 12), kinds)
    }

    @Test
    fun `every fixture parses to exactly its expected fields`() {
        val failures = mutableListOf<String>()
        for (fixture in fixtures) {
            val id = fixture.getString("id")
            val parsed = TelebirrSmsParser.parse(fixture.getString("sender"), fixture.getString("body"))
            val kind = fixture.getString("kind")
            if (kind == "ignore") {
                if (parsed != null) failures += "$id: expected no event, got $parsed"
                continue
            }
            if (parsed == null) {
                failures += "$id: not parsed"
                continue
            }
            if (parsed.kind.name.lowercase() != kind) failures += "$id: kind ${parsed.kind}, expected $kind"
            val expected = fixture.getJSONObject("expected")
            for ((field, read) in fields) {
                val actual = read(parsed)
                val wanted = expected.optString(field, "").ifEmpty { null }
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
        val credit = fixtures.first { it.getString("id") == "credit_p2p_01" }.getString("body")
        assertNotNull(TelebirrSmsParser.parse("127", credit))
        assertNotNull(TelebirrSmsParser.parse(" 127 ", credit))
        for (sender in listOf("telebirr", "+251127", "1270", "", "CBE")) assertNull(TelebirrSmsParser.parse(sender, credit), sender)
    }

    @Test
    fun `amounts are normalised to two decimals without separators`() {
        assertEquals("2206.02", TelebirrSmsParser.decimal("2,206.02"))
        assertEquals("5000.00", TelebirrSmsParser.decimal("5000"))
        assertEquals("8.50", TelebirrSmsParser.decimal("8.5"))
        assertEquals("1234567.89", TelebirrSmsParser.decimal("1,234,567.89"))
    }

    @Test
    fun `parsed SMS never print names, phones or balances`() {
        val text = TelebirrSmsParser.parse("127", fixtures.first { it.getString("id") == "credit_p2p_01" }.getString("body")).toString()
        assertTrue("Bereket" !in text && "9571" !in text && "4624" !in text, text)
    }
}
