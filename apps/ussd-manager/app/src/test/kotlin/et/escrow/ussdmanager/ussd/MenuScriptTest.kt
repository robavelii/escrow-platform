package et.escrow.ussdmanager.ussd

import et.escrow.ussdmanager.channel.ecKeys
import et.escrow.ussdmanager.channel.sign
import et.escrow.ussdmanager.channel.testCipher
import et.escrow.ussdmanager.command.CommandType
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MenuScriptTest {
    @get:Rule val folder = TemporaryFolder()

    private val source = File(System.getProperty("menu.scripts"), "telebirr.json").readText()
    private val commandKeys = ecKeys()
    private val store by lazy { MenuScriptStore(File(folder.root, "menu-script.json"), commandKeys.public) }

    private fun envelope(
        json: String,
        keys: java.security.KeyPair = commandKeys,
    ): String {
        val bytes = json.toByteArray()
        val encoder = Base64.getUrlEncoder().withoutPadding()
        return JSONObject()
            .put(
                "script",
                encoder.encodeToString(bytes),
            ).put("signature", encoder.encodeToString(sign(keys, bytes)))
            .toString()
    }

    private fun withVersion(version: Int) = JSONObject(source).put("version", version).toString()

    private fun edited(edit: JSONObject.() -> Unit) = JSONObject(source).apply(edit).toString()

    @Test
    fun `the committed script parses, with a complete payout and a balance check that can only be dry-run`() {
        val script = committedScript()
        assertEquals(1, script.version)
        assertEquals("*127#", script.code)
        assertTrue(script.flows.getValue(CommandType.PAYOUT).complete)
        assertFalse(script.flows.getValue(CommandType.BALANCE_CHECK).complete)
    }

    @Test
    fun `malformed or unsafe scripts are refused whole`() {
        fun refused(json: String) = assertFailsWith<IllegalArgumentException> { MenuScript.parse(json) }
        refused(edited { put("schema", 2) })
        refused(edited { remove("schema") })
        refused(edited { put("code", "*127") })
        val payout = { s: JSONObject -> s.getJSONObject("flows").getJSONArray("PAYOUT") }
        refused(edited { payout(this).put(JSONObject().put("expect", "^x$").put("send", "pin")) })
        refused(edited { payout(this).getJSONObject(9).put("check", org.json.JSONArray().put("amount")) })
        refused(edited { payout(this).getJSONObject(3).put("send", "balance") })
        refused(edited { payout(this).getJSONObject(4).put("check", org.json.JSONArray().put("name")) })
        refused(edited { payout(this).getJSONObject(0).put("send", "recipient") })
        refused(edited { payout(this).put(0, JSONObject().put("expect", "^x$").put("final", true)) })
    }

    @Test
    fun `only a script signed by the command key is installed, and it is re-verified on every load`() {
        assertNull(store.current())
        assertFailsWith<MenuScriptRejected> { store.install(envelope(source, keys = ecKeys())) }
        val signed = JSONObject(envelope(source))
        val altered =
            JSONObject(
                envelope(source),
            ).put("script", JSONObject(envelope(withVersion(1).replace("Escrow payout", "x"))).getString("script"))
        assertFailsWith<MenuScriptRejected> { store.install(altered.toString()) }
        assertFailsWith<MenuScriptRejected> { store.install("{}") }
        assertNull(store.current(), "nothing was installed")

        assertEquals(1, store.install(signed.toString()).version)
        assertEquals(1, MenuScriptStore(File(folder.root, "menu-script.json"), commandKeys.public).current()?.version)
        assertNull(MenuScriptStore(File(folder.root, "menu-script.json"), ecKeys().public).current(), "another key does not verify it")
        assertNull(MenuScriptStore(File(folder.root, "menu-script.json"), null).current(), "no command key, no script")

        File(folder.root, "menu-script.json").writeText(altered.toString())
        assertNull(
            MenuScriptStore(File(folder.root, "menu-script.json"), commandKeys.public).current(),
            "a file altered on disk is no script",
        )
    }

    @Test
    fun `scripts only move forward`() {
        store.install(envelope(withVersion(2)))
        assertFailsWith<MenuScriptRejected> { store.install(envelope(withVersion(1))) }
        assertEquals(2, store.current()?.version)
        assertEquals(3, store.install(envelope(withVersion(3))).version)
        val same = File(folder.root, "menu-script.json").readText()
        assertEquals(3, store.install(same).version, "re-installing the same envelope is harmless")
    }

    @Test
    fun `the PIN is sealed at rest and wiped from memory after use`() {
        val file = File(folder.root, "pin.bin")
        val vault = PinVault(file, testCipher())
        assertFalse(vault.isSet())
        val entered = "246810".toCharArray()
        vault.store(entered)
        assertContentEquals(CharArray(6), entered, "the caller's copy is wiped")
        assertFalse("246810" in String(file.readBytes(), Charsets.ISO_8859_1))

        var seen: CharArray? = null
        vault.withPin {
            assertEquals("246810", String(it))
            seen = it
        }
        assertContentEquals(CharArray(6), seen, "wiped once the step returns")
        assertFailsWith<IllegalStateException> { vault.withPin { error("boom") } }
        for (bad in listOf("123", "123456789", "12a456")) assertFailsWith<IllegalArgumentException> { vault.store(bad.toCharArray()) }
        assertEquals("PinVault(set=true)", vault.toString())
        vault.clear()
        assertFalse(vault.isSet())
    }
}
