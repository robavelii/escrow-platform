package et.escrow.ussdmanager.integrity.checks

import et.escrow.ussdmanager.integrity.CheckResult
import et.escrow.ussdmanager.integrity.IntegrityCheck

fun interface PropertySource {
    /** Returns the property value, or null/blank when it is not set. */
    fun get(key: String): String?
}

/**
 * Supporting signal from boot properties. Spoofable on a rooted device, so it only ever adds denials;
 * [KeyAttestationCheck] is the authoritative bootloader check.
 */
class BootPropertiesCheck(
    private val properties: PropertySource,
) : IntegrityCheck {
    override val name = "boot-properties"

    override fun run(): CheckResult {
        val bootState = properties.get("ro.boot.verifiedbootstate").orEmpty().trim()
        if (bootState != "green") return CheckResult.Fail("verifiedbootstate is '${bootState.ifEmpty { "unset" }}'")

        val flashLocked = properties.get("ro.boot.flash.locked").orEmpty().trim()
        val vbmetaState = properties.get("ro.boot.vbmeta.device_state").orEmpty().trim()
        if (flashLocked.isNotEmpty() && flashLocked != "1") return CheckResult.Fail("flash.locked is '$flashLocked'")
        if (vbmetaState.isNotEmpty() && vbmetaState != "locked") return CheckResult.Fail("vbmeta.device_state is '$vbmetaState'")
        if (flashLocked.isEmpty() && vbmetaState.isEmpty()) return CheckResult.Fail("no bootloader lock property present")
        return CheckResult.Pass
    }
}
