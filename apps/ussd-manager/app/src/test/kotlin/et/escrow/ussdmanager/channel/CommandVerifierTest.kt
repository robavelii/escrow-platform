package et.escrow.ussdmanager.channel

import et.escrow.ussdmanager.api.Envelope
import et.escrow.ussdmanager.command.CommandType
import et.escrow.ussdmanager.command.CommandVerifier
import et.escrow.ussdmanager.command.Verification
import org.json.JSONObject
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CommandVerifierTest {
    private val backend = CommandSigner()
    private val now = Instant.parse("2026-10-13T12:00:00Z")
    private val verifier = CommandVerifier(backend.keys.public, "device-1", Clock.fixed(now, ZoneOffset.UTC))
    private val never: (String) -> Boolean = { false }

    private fun invalid(
        json: JSONObject,
        seen: (String) -> Boolean = never,
    ): String = assertIs<Verification.Invalid>(verifier.verify(backend.envelope(json), seen)).reason

    @Test
    fun `a signed, current payout for this device is valid`() {
        val command =
            assertIs<Verification.Valid>(
                verifier.verify(backend.envelope(backend.payout("device-1", issuedAt = now)), never),
            ).command
        assertEquals(CommandType.PAYOUT, command.type)
        assertEquals("4950.00", command.payload["amount"])
        assertTrue("251900000000" !in command.toString(), "the recipient never reaches logs")
    }

    @Test
    fun `tampered, foreign or unsigned commands are invalid`() {
        val good = backend.envelope(backend.payout("device-1", issuedAt = now))
        val tampered = Envelope(String(good.command).replace("4950.00", "9950.00").toByteArray(), good.signature)
        assertEquals("signature does not verify", assertIs<Verification.Invalid>(verifier.verify(tampered, never)).reason)
        val otherKey = CommandSigner().envelope(backend.payout("device-1", issuedAt = now))
        assertNull(assertIs<Verification.Invalid>(verifier.verify(otherKey, never)).id)
        assertIs<Verification.Invalid>(verifier.verify(Envelope(good.command, ByteArray(0)), never))
        val noKey = CommandVerifier(null, "device-1")
        assertEquals("no command key configured", assertIs<Verification.Invalid>(noKey.verify(good, never)).reason)
        assertEquals(null, CommandVerifier.commandKey("not base64"))
        assertEquals(backend.keys.public, CommandVerifier.commandKey(Base64.getEncoder().encodeToString(backend.keys.public.encoded)))
    }

    @Test
    fun `each broken rule is refused with its reason`() {
        val base = { backend.payout("device-1", issuedAt = now) }
        assertEquals("command is for another device", invalid(backend.payout("device-2", issuedAt = now)))
        assertEquals("command expired", invalid(backend.payout("device-1", issuedAt = now.minusSeconds(600), expiresAt = now)))
        assertEquals("command issued in the future", invalid(backend.payout("device-1", issuedAt = now.plusSeconds(120))))
        assertEquals("command lives too long", invalid(backend.payout("device-1", issuedAt = now, expiresAt = now.plusSeconds(601))))
        assertEquals("unknown command type", invalid(base().put("type", "WIPE")))
        assertEquals("payout to an invalid recipient", invalid(backend.payout("device-1", issuedAt = now, recipient = "+1 555 0100")))
        for (amount in listOf("0", "0.00", "12.345", "-5", "1e3", "")) {
            assertEquals("payout with an invalid amount", invalid(backend.payout("device-1", issuedAt = now, amount = amount)), amount)
        }
        assertEquals("payout not in ETB", invalid(base().also { it.getJSONObject("payload").put("currency", "USD") }))
        assertEquals("payout without an intent id", invalid(base().also { it.getJSONObject("payload").remove("intentId") }))
        assertEquals("payout without a menu script version", invalid(base().also { it.getJSONObject("payload").remove("menuScript") }))
        assertEquals(
            "payout without a menu script version",
            invalid(base().also { it.getJSONObject("payload").put("menuScript", "latest") }),
        )
        assertEquals("command without a valid id", invalid(base().put("id", "not-a-uuid")))
        val notAnObject = Envelope("[]".toByteArray(), sign(backend.keys, "[]".toByteArray()))
        assertEquals("unreadable command", assertIs<Verification.Invalid>(verifier.verify(notAnObject, never)).reason)
    }

    @Test
    fun `a command seen before is a replay`() {
        val json = backend.payout("device-1", issuedAt = now)
        val replay = assertIs<Verification.Invalid>(verifier.verify(backend.envelope(json), { it == json.getString("id") }))
        assertTrue(replay.replay)
        assertEquals(json.getString("id"), replay.id)
    }
}
