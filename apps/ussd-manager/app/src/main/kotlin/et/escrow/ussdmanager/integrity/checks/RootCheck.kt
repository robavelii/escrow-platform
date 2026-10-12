package et.escrow.ussdmanager.integrity.checks

import et.escrow.ussdmanager.integrity.CheckResult
import et.escrow.ussdmanager.integrity.IntegrityCheck

interface FileProbe {
    fun exists(path: String): Boolean

    /** Text of a readable file, or null if it cannot be read. */
    fun readText(path: String): String?
}

/** Looks for root managers, su binaries, test-signed builds and in-process hooking frameworks. */
class RootCheck(
    private val files: FileProbe,
    private val buildTags: String?,
) : IntegrityCheck {
    override val name = "root-and-hooks"

    override fun run(): CheckResult {
        if (buildTags.orEmpty().contains("test-keys")) return CheckResult.Fail("build is signed with test-keys")
        SU_PATHS.firstOrNull(files::exists)?.let { return CheckResult.Fail("root artifact present: $it") }
        val maps = files.readText("/proc/self/maps") ?: return CheckResult.Fail("cannot read process memory map")
        HOOK_MARKERS.firstOrNull { maps.contains(it, ignoreCase = true) }?.let {
            return CheckResult.Fail("hooking framework loaded: $it")
        }
        return CheckResult.Pass
    }

    companion object {
        val SU_PATHS =
            listOf(
                "/system/bin/su",
                "/system/xbin/su",
                "/sbin/su",
                "/su/bin/su",
                "/vendor/bin/su",
                "/system/bin/.ext/su",
                "/system/app/Superuser.apk",
                "/data/adb/magisk",
                "/data/adb/ksu",
                "/data/adb/ap",
            )
        val HOOK_MARKERS = listOf("frida", "xposed", "lsposed", "substrate", "edxp", "riru", "zygisk")
    }
}
