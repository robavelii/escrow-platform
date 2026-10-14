package et.escrow.ussdmanager.ussd

import et.escrow.ussdmanager.command.CommandType
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.PublicKey
import java.security.Signature
import java.util.Base64

/**
 * The Telebirr `*127#` menu as data (DEVICE_GATEWAY_PLAN §4, `MenuScript`): for each command type, the screens to
 * expect in order and what to answer on each. Delivered signed with the command key and version-pinned (see
 * [MenuScriptStore]); the source lives in `apps/ussd-manager/menu-scripts/`.
 *
 * When Telebirr changes its menus, the script changes, not the app: options are chosen by label, so added or
 * renumbered items need nothing; changed wording needs a new script version. Until then a changed screen aborts the
 * session safely before the PIN.
 */
data class MenuScript(
    val operator: String,
    val version: Int,
    val code: String,
    val flows: Map<CommandType, Flow>,
    /** Patterns that name a definitive refusal (low balance, bad number), for a clearer reason when a flow aborts. */
    val failures: List<Regex>,
    /** Constant answers the script refers to by name, e.g. the transfer comment. */
    val values: Map<String, String>,
) {
    data class Flow(
        val steps: List<Step>,
    ) {
        /** A complete flow ends on the screen that closes the session; an incomplete one can only be dry-run. */
        val complete: Boolean get() = steps.last().action == Action.Final
    }

    data class Step(
        /** Matched against the normalised screen text ([UssdScreen.text]). Named groups feed [checks]. */
        val expect: Regex,
        val action: Action,
        /** Named groups whose text must equal what this device typed, character for character, before going on. */
        val checks: List<String>,
    )

    sealed interface Action {
        /** Pick the one numbered option whose label matches; abort if none or several do. */
        data class Choose(
            val label: Regex,
        ) : Action

        /** Type a value: `recipient`, `amount`, `pin`, or a name from [MenuScript.values]. */
        data class Send(
            val field: String,
        ) : Action

        /** The last screen of the session: read it, then close it. */
        data object Final : Action
    }

    companion object {
        const val PIN = "pin"

        /** The script format this app understands. A newer format needs a newer app and is refused, never guessed at. */
        const val SCHEMA = 1
        private val FIELDS = setOf("recipient", "amount", PIN)
        private val CHECKABLE = setOf("recipient", "amount")

        /** Parses and validates a script. Anything malformed is refused whole: a half-understood script never runs. */
        fun parse(json: String): MenuScript {
            val root = JSONObject(json)
            val schema = root.optInt("schema", 0)
            require(schema == SCHEMA) { "menu script schema $schema is not supported (this app reads schema $SCHEMA)" }
            val values = root.optJSONObject("values")?.let { v -> v.keys().asSequence().associateWith { v.getString(it) } }.orEmpty()
            val flows =
                root.getJSONObject("flows").let { f ->
                    f.keys().asSequence().associate { type -> CommandType.valueOf(type) to flow(f.getJSONArray(type), values.keys) }
                }
            val version = root.getInt("version")
            require(version > 0) { "version must be positive" }
            val code = root.getString("code")
            require(Regex("""^\*\d{2,4}#$""").matches(code)) { "not a USSD code" }
            return MenuScript(
                operator = root.getString("operator"),
                version = version,
                code = code,
                flows = flows,
                failures = root.optJSONArray("failures")?.let { a -> (0 until a.length()).map { Regex(a.getString(it)) } }.orEmpty(),
                values = values,
            )
        }

        private fun flow(
            array: JSONArray,
            constants: Set<String>,
        ): Flow {
            require(array.length() > 0) { "empty flow" }
            val steps = (0 until array.length()).map { step(array.getJSONObject(it), constants) }
            val pins = steps.indexOfFirst { it.action == Action.Send(PIN) }
            require(steps.count { it.action == Action.Send(PIN) } <= 1) { "a flow enters the PIN at most once" }
            require(steps.dropLast(1).none { it.action == Action.Final }) { "only the last step can close the session" }
            if (pins >= 0) {
                // Every check must happen before the PIN: after it, nothing can be called off.
                require(steps.drop(pins).none { it.checks.isNotEmpty() }) { "checks must come before the PIN" }
                require(steps.drop(pins + 1).all { it.action == Action.Final }) { "only the closing screen may follow the PIN" }
            }
            return Flow(steps)
        }

        private fun step(
            json: JSONObject,
            constants: Set<String>,
        ): Step {
            val actions = listOf("choose", "send", "final").filter(json::has)
            require(actions.size == 1) { "each step has exactly one of choose, send or final" }
            val action =
                when (actions.single()) {
                    "choose" -> Action.Choose(Regex(json.getString("choose")))
                    "send" ->
                        Action.Send(json.getString("send")).also {
                            require(it.field in FIELDS || it.field in constants) { "unknown field '${it.field}'" }
                        }
                    else -> Action.Final.also { require(json.getBoolean("final")) { "final must be true" } }
                }
            val checks = json.optJSONArray("check")?.let { a -> (0 until a.length()).map(a::getString) }.orEmpty()
            require(checks.all { it in CHECKABLE }) { "only recipient and amount can be checked" }
            val expect = Regex(json.getString("expect"))
            require(checks.all { "(?<$it>" in expect.pattern }) { "a checked field needs a named group in expect" }
            return Step(expect, action, checks)
        }
    }
}

class MenuScriptRejected(
    message: String,
) : RuntimeException(message)

/**
 * Holds the installed menu script. A script is accepted only inside an envelope signed by the command key (the same
 * key that signs commands, so whoever cannot issue commands cannot change how they run), and only at a version
 * higher than the installed one: no downgrade, no unsigned or altered script. The envelope is kept as delivered and
 * re-verified whenever it is loaded.
 */
class MenuScriptStore(
    private val file: File,
    private val commandKey: PublicKey?,
) {
    @Volatile private var cached: MenuScript? = null

    /** The installed script, or null when there is none (or it no longer verifies, which is treated as none). */
    @Synchronized
    fun current(): MenuScript? {
        cached?.let { return it }
        if (!file.exists()) return null
        return runCatching { open(file.readText()) }.getOrNull()?.also { cached = it }
    }

    /** Verifies and installs [envelope] (`{"script", "signature"}`, both base64url). Returns the installed script. */
    @Synchronized
    fun install(envelope: String): MenuScript {
        val script = open(envelope)
        val installed = current()
        if (installed != null && script.version <= installed.version) {
            if (script.version == installed.version && file.readText() == envelope) return installed
            throw MenuScriptRejected("menu script v${script.version} is not newer than the installed v${installed.version}")
        }
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(envelope)
        check(tmp.renameTo(file)) { "could not install the menu script" }
        cached = script
        return script
    }

    private fun open(envelope: String): MenuScript {
        val key = commandKey ?: throw MenuScriptRejected("no command key configured")
        val json = runCatching { JSONObject(envelope) }.getOrNull() ?: throw MenuScriptRejected("unreadable envelope")
        val decoder = Base64.getUrlDecoder()
        val bytes = runCatching { decoder.decode(json.getString("script")) }.getOrNull() ?: throw MenuScriptRejected("no script")
        val signature = runCatching { decoder.decode(json.getString("signature")) }.getOrNull() ?: throw MenuScriptRejected("no signature")
        val valid =
            runCatching {
                Signature.getInstance("SHA256withECDSA").run {
                    initVerify(key)
                    update(bytes)
                    verify(signature)
                }
            }.getOrDefault(false)
        if (!valid) throw MenuScriptRejected("menu script signature does not verify")
        return runCatching { MenuScript.parse(String(bytes, Charsets.UTF_8)) }
            .getOrElse { throw MenuScriptRejected("invalid menu script: ${it.message}") }
    }
}
