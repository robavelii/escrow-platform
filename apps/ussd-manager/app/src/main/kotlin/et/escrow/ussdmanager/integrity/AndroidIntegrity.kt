package et.escrow.ussdmanager.integrity

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Debug
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import et.escrow.ussdmanager.BuildConfig
import et.escrow.ussdmanager.integrity.checks.AttestationSource
import et.escrow.ussdmanager.integrity.checks.BootPropertiesCheck
import et.escrow.ussdmanager.integrity.checks.FileProbe
import et.escrow.ussdmanager.integrity.checks.KeyAttestationCheck
import et.escrow.ussdmanager.integrity.checks.PropertySource
import et.escrow.ussdmanager.integrity.checks.RootCheck
import et.escrow.ussdmanager.integrity.checks.RuntimeCheck
import et.escrow.ussdmanager.integrity.checks.RuntimeState
import et.escrow.ussdmanager.integrity.checks.SigningCertificateCheck
import et.escrow.ussdmanager.integrity.checks.adbRunning
import java.io.File
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.TimeUnit

/** Wires the platform-independent checks to real Android APIs. */
object AndroidIntegrity {
    fun gate(context: Context): IntegrityGate =
        IntegrityGate(
            listOf(
                KeyAttestationCheck(KeyStoreAttestationSource),
                BootPropertiesCheck(GetpropSource),
                RootCheck(SystemFileProbe, Build.TAGS),
                RuntimeCheck(allowUsbDebugging = BuildConfig.ADB_TEST_BUILD) { runtimeState(context) },
                SigningCertificateCheck(BuildConfig.EXPECTED_SIGNING_CERT_SHA256) { signingCertificates(context) },
            ),
        )

    private fun runtimeState(context: Context) =
        RuntimeState(
            debuggerAttached = Debug.isDebuggerConnected() || Debug.waitingForDebugger(),
            appDebuggable = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0,
            adbEnabled =
                Settings.Global.getInt(context.contentResolver, Settings.Global.ADB_ENABLED, 0) != 0 ||
                    adbRunning(GetpropSource),
        )

    private fun signingCertificates(context: Context): List<ByteArray> {
        val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        val signingInfo = info.signingInfo ?: return emptyList()
        if (signingInfo.hasMultipleSigners()) return signingInfo.apkContentsSigners.map { it.toByteArray() }
        return signingInfo.signingCertificateHistory.takeLast(1).map { it.toByteArray() }
    }

    private object KeyStoreAttestationSource : AttestationSource {
        private const val ALIAS = "integrity-gate-attestation"

        override fun attest(challenge: ByteArray): ByteArray {
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            try {
                val spec =
                    KeyGenParameterSpec
                        .Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                        .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                        .setDigests(KeyProperties.DIGEST_SHA256)
                        .setAttestationChallenge(challenge)
                        .build()
                KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply { initialize(spec) }.generateKeyPair()
                val leaf =
                    keyStore.getCertificateChain(ALIAS)?.firstOrNull() as? X509Certificate
                        ?: error("no attestation certificate chain")
                return leaf.getExtensionValue(AttestationRecordParser.OID) ?: error("attestation extension missing")
            } finally {
                keyStore.deleteEntry(ALIAS)
            }
        }
    }

    private object GetpropSource : PropertySource {
        override fun get(key: String): String? {
            require(key.matches(Regex("^[a-z0-9._]+$"))) { "invalid property key" }
            val process = ProcessBuilder("/system/bin/getprop", key).redirectErrorStream(true).start()
            if (!process.waitFor(2, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                error("getprop timed out")
            }
            return process.inputStream
                .bufferedReader()
                .use { it.readText() }
                .trim()
        }
    }

    private object SystemFileProbe : FileProbe {
        override fun exists(path: String) = File(path).exists()

        override fun readText(path: String): String? = runCatching { File(path).readText() }.getOrNull()
    }
}
