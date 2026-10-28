package et.escrow.ussdmanager.integrity.checks

import et.escrow.ussdmanager.integrity.CheckResult
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals

class RuntimeAndSigningCheckTest {
    private val clean = RuntimeState(debuggerAttached = false, appDebuggable = false, adbEnabled = false)

    @Test
    fun `runtime passes only with no debugger, release build and ADB off`() {
        assertEquals(CheckResult.Pass, RuntimeCheck { clean }.run())
        assertEquals(CheckResult.Fail("debugger attached"), RuntimeCheck { clean.copy(debuggerAttached = true) }.run())
        assertEquals(CheckResult.Fail("app is debuggable"), RuntimeCheck { clean.copy(appDebuggable = true) }.run())
        assertEquals(CheckResult.Fail("USB debugging is enabled"), RuntimeCheck { clean.copy(adbEnabled = true) }.run())
    }

    @Test
    fun `the adbTest build allows USB debugging and nothing else`() {
        val adbTest = { state: RuntimeState -> RuntimeCheck(allowUsbDebugging = true) { state }.run() }
        assertEquals(CheckResult.Pass, adbTest(clean.copy(adbEnabled = true)))
        assertEquals(CheckResult.Fail("debugger attached"), adbTest(clean.copy(adbEnabled = true, debuggerAttached = true)))
        assertEquals(CheckResult.Fail("app is debuggable"), adbTest(clean.copy(adbEnabled = true, appDebuggable = true)))
    }

    @Test
    fun `adb counts as on when adbd runs or a USB function lists it`() {
        fun props(vararg kv: Pair<String, String>) = PropertySource { mapOf(*kv)[it] }
        assertEquals(false, adbRunning(props()))
        assertEquals(false, adbRunning(props("init.svc.adbd" to "stopped", "persist.sys.usb.config" to "mtp")))
        assertEquals(true, adbRunning(props("init.svc.adbd" to "running")))
        assertEquals(true, adbRunning(props("init.svc.adbd" to "restarting")))
        assertEquals(true, adbRunning(props("persist.sys.usb.config" to "adb")))
        assertEquals(true, adbRunning(props("sys.usb.state" to "mtp,adb")))
        assertEquals(false, adbRunning(props("sys.usb.config" to "adbx")))
    }

    private val cert = "certificate-bytes".toByteArray()
    private val certSha256 = MessageDigest.getInstance("SHA-256").digest(cert).joinToString("") { "%02x".format(it) }

    @Test
    fun `signing check passes for the pinned certificate`() {
        assertEquals(CheckResult.Pass, SigningCertificateCheck(certSha256) { listOf(cert) }.run())
        assertEquals(CheckResult.Pass, SigningCertificateCheck(certSha256.uppercase()) { listOf(cert) }.run())
    }

    @Test
    fun `signing check fails for another certificate`() {
        assertEquals(
            CheckResult.Fail("APK signing certificate does not match"),
            SigningCertificateCheck(certSha256) { listOf("other".toByteArray()) }.run(),
        )
    }

    @Test
    fun `signing check fails when the build has no pin`() {
        assertEquals(CheckResult.Fail("no pinned signing certificate in this build"), SigningCertificateCheck("") { listOf(cert) }.run())
    }

    @Test
    fun `signing check fails for zero or multiple signers`() {
        assertEquals(CheckResult.Fail("expected exactly one signer"), SigningCertificateCheck(certSha256) { emptyList() }.run())
        assertEquals(CheckResult.Fail("expected exactly one signer"), SigningCertificateCheck(certSha256) { listOf(cert, cert) }.run())
    }
}
