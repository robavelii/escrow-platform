package et.escrow.ussdmanager

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import et.escrow.ussdmanager.integrity.AndroidIntegrity
import et.escrow.ussdmanager.integrity.GateDecision
import et.escrow.ussdmanager.integrity.IntegrityGate
import et.escrow.ussdmanager.sms.InboxScanner
import et.escrow.ussdmanager.sms.Sms
import et.escrow.ussdmanager.ui.GateScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.minutes

class MainActivity : ComponentActivity() {
    private lateinit var gate: IntegrityGate
    private var decision by mutableStateOf<GateDecision?>(null)

    private val smsPermissions = arrayOf(Manifest.permission.RECEIVE_SMS, Manifest.permission.READ_SMS)

    private val requestSms =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
            if (granted.values.all { it }) rescanInbox()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // No screenshots, screen recording, or previews in the recents screen.
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        gate = AndroidIntegrity.gate(applicationContext)

        setContent {
            GateScreen(
                decision,
                showFailureDetails = BuildConfig.DEBUG || BuildConfig.ADB_TEST_BUILD,
                testBuild = BuildConfig.ADB_TEST_BUILD,
            )
        }

        // Re-verify every time the app comes to the foreground and every 15 minutes while it stays there.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    decision = withContext(Dispatchers.Default) { gate.evaluate() }
                    if (decision == GateDecision.Allowed) ensureSmsAccess()
                    delay(REVERIFY_INTERVAL)
                }
            }
        }
    }

    /** SMS ingest needs the SMS permissions; asked for only once the device has passed the integrity gate. */
    private fun ensureSmsAccess() {
        val missing = smsPermissions.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) rescanInbox() else requestSms.launch(missing.toTypedArray())
    }

    private fun rescanInbox() {
        val context = applicationContext
        lifecycleScope.launch(Dispatchers.IO) { InboxScanner(context, Sms.ingest(context)).rescan() }
    }

    override fun onStop() {
        super.onStop()
        // Leaving the foreground relocks the app; access requires a fresh check on return.
        decision = null
    }

    private companion object {
        val REVERIFY_INTERVAL = 15.minutes
    }
}
