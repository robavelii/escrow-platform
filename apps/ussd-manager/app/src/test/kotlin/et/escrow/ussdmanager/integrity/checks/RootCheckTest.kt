package et.escrow.ussdmanager.integrity.checks

import et.escrow.ussdmanager.integrity.CheckResult
import kotlin.test.Test
import kotlin.test.assertEquals

class RootCheckTest {
    private class FakeFiles(
        val present: Set<String> = emptySet(),
        val maps: String? = "7f00-7f10 r-xp /system/lib64/libc.so",
    ) : FileProbe {
        override fun exists(path: String) = path in present

        override fun readText(path: String) = if (path == "/proc/self/maps") maps else null
    }

    @Test
    fun `passes on a clean release device`() {
        assertEquals(CheckResult.Pass, RootCheck(FakeFiles(), "release-keys").run())
    }

    @Test
    fun `fails on test-keys builds`() {
        assertEquals(CheckResult.Fail("build is signed with test-keys"), RootCheck(FakeFiles(), "test-keys").run())
    }

    @Test
    fun `fails when any su or root-manager artifact exists`() {
        for (path in RootCheck.SU_PATHS) {
            assertEquals(
                CheckResult.Fail("root artifact present: $path"),
                RootCheck(FakeFiles(present = setOf(path)), "release-keys").run(),
            )
        }
    }

    @Test
    fun `fails when a hooking framework is mapped into the process`() {
        val result = RootCheck(FakeFiles(maps = "7f00-7f10 r-xp /data/local/tmp/frida-agent-64.so"), "release-keys").run()
        assertEquals(CheckResult.Fail("hooking framework loaded: frida"), result)
    }

    @Test
    fun `fails when the memory map cannot be read`() {
        assertEquals(CheckResult.Fail("cannot read process memory map"), RootCheck(FakeFiles(maps = null), "release-keys").run())
    }
}
