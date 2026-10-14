package et.escrow.devices

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.core.io.ResourceLoader
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64

/**
 * The command key (DEVICE_API.md, "Keys"): an EC P-256 key whose public half is built into the app. It signs every
 * command and every menu script; the app executes or installs nothing it cannot verify with it. Configured as base64
 * PKCS#8 from the secret store (`devices.command-key.private-key`). Without it nothing is signed, so no device payout
 * can be issued.
 */
@Component
class CommandKey(
    @Value("\${devices.command-key.private-key:}") encoded: String,
) {
    private val key: PrivateKey? = encoded.ifBlank { null }?.let(::parse)

    val configured: Boolean get() = key != null

    /** ECDSA P-256 / SHA-256, DER: what the app's `SHA256withECDSA` verifies. */
    fun sign(bytes: ByteArray): ByteArray {
        val key = key ?: throw IllegalStateException("no command key is configured")
        return Signature.getInstance("SHA256withECDSA").run {
            initSign(key)
            update(bytes)
            sign()
        }
    }

    override fun toString() = "CommandKey(configured=$configured)"

    private companion object {
        fun parse(encoded: String): PrivateKey {
            val key =
                runCatching {
                    KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(encoded.trim())))
                }.getOrElse { throw IllegalArgumentException("devices.command-key.private-key is not a base64 PKCS#8 EC key") }
            val p256 =
                AlgorithmParameters
                    .getInstance("EC")
                    .apply { init(ECGenParameterSpec("secp256r1")) }
                    .getParameterSpec(ECParameterSpec::class.java)
            val params = (key as ECPrivateKey).params
            require(params.order == p256.order && params.generator == p256.generator && params.curve == p256.curve) {
                "the command key must be on P-256, the curve the app verifies"
            }
            return key
        }
    }
}

/** The current menu script as served to devices: its exact bytes, its version, and the command key's signature. */
class SignedMenuScript(
    val bytes: ByteArray,
    val version: Int,
    val signature: ByteArray,
)

/**
 * The `*127#` menu script devices run payouts with (`apps/ussd-manager/menu-scripts`, packaged into the backend at
 * build time). Its version goes into every PAYOUT command, and the device refuses a payout if it holds another
 * version. Only the schema and version are read here; the app validates the script fully before installing it.
 */
@Component
class MenuScripts(
    resources: ResourceLoader,
    json: JsonMapper,
    commandKey: CommandKey,
    @Value("\${devices.menu-script.location:classpath:menu-scripts/telebirr.json}") location: String,
) {
    /** Null when there is no script or no command key to sign it: then no payout command can be issued. */
    val current: SignedMenuScript? =
        run {
            val resource = resources.getResource(location)
            if (!resource.exists()) {
                log.warn("no menu script at {}: device payouts are unavailable", location)
                return@run null
            }
            val bytes = resource.inputStream.use { it.readAllBytes() }
            val tree = json.readTree(bytes)
            require(tree["schema"]?.asInt() == SCHEMA) { "menu script at $location is not schema $SCHEMA" }
            val version = tree["version"]?.asInt() ?: 0
            require(version in 1..MAX_VERSION) { "menu script at $location has no valid version" }
            if (!commandKey.configured) {
                log.warn("no command key: menu script v{} cannot be signed and device payouts are unavailable", version)
                return@run null
            }
            SignedMenuScript(bytes, version, commandKey.sign(bytes))
        }

    private companion object {
        const val SCHEMA = 1

        /** The app accepts versions of at most six digits in a command. */
        const val MAX_VERSION = 999_999
        val log = LoggerFactory.getLogger(MenuScripts::class.java)
    }
}
