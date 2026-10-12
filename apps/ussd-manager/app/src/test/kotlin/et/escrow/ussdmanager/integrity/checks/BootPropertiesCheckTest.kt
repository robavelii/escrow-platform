package et.escrow.ussdmanager.integrity.checks

import et.escrow.ussdmanager.integrity.CheckResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class BootPropertiesCheckTest {
    private fun run(vararg props: Pair<String, String>) = BootPropertiesCheck { props.toMap()[it] }.run()

    private val green = "ro.boot.verifiedbootstate" to "green"

    @Test
    fun `passes for a green, locked device`() {
        assertEquals(CheckResult.Pass, run(green, "ro.boot.flash.locked" to "1", "ro.boot.vbmeta.device_state" to "locked"))
        assertEquals(CheckResult.Pass, run(green, "ro.boot.vbmeta.device_state" to "locked"))
        assertEquals(CheckResult.Pass, run(green, "ro.boot.flash.locked" to "1"))
    }

    @Test
    fun `fails unless verified boot is green`() {
        for (state in listOf("orange", "yellow", "red", "")) {
            assertIs<CheckResult.Fail>(run("ro.boot.verifiedbootstate" to state, "ro.boot.flash.locked" to "1"))
        }
    }

    @Test
    fun `fails when any lock property says unlocked`() {
        assertIs<CheckResult.Fail>(run(green, "ro.boot.flash.locked" to "0", "ro.boot.vbmeta.device_state" to "locked"))
        assertIs<CheckResult.Fail>(run(green, "ro.boot.flash.locked" to "1", "ro.boot.vbmeta.device_state" to "unlocked"))
    }

    @Test
    fun `fails when no lock property is present`() {
        assertEquals(CheckResult.Fail("no bootloader lock property present"), run(green))
    }
}
