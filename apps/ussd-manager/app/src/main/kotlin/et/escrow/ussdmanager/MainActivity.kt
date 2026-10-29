package et.escrow.ussdmanager

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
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
import et.escrow.ussdmanager.device.EnrolmentOutcome
import et.escrow.ussdmanager.gateway.Gateway
import et.escrow.ussdmanager.integrity.AndroidIntegrity
import et.escrow.ussdmanager.integrity.GateDecision
import et.escrow.ussdmanager.integrity.IntegrityGate
import et.escrow.ussdmanager.sms.InboxScanner
import et.escrow.ussdmanager.sms.Sms
import et.escrow.ussdmanager.ui.GateScreen
import et.escrow.ussdmanager.ui.GatewayView
import et.escrow.ussdmanager.ui.PayoutReadiness
import et.escrow.ussdmanager.ussd.Ussd
import et.escrow.ussdmanager.ussd.UssdAccessibilityService
import et.escrow.ussdmanager.ussd.otherAccessibilityServices
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class MainActivity : ComponentActivity() {
    private lateinit var gate: IntegrityGate
    private var decision by mutableStateOf<GateDecision?>(null)
    private var readiness by mutableStateOf<PayoutReadiness?>(null)
    private var gateway by mutableStateOf<GatewayView?>(null)

    private val smsPermissions =
        arrayOf(Manifest.permission.RECEIVE_SMS, Manifest.permission.READ_SMS, Manifest.permission.CALL_PHONE) +
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) arrayOf(Manifest.permission.POST_NOTIFICATIONS) else emptyArray()

    private val requestSms =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
            if (granted[Manifest.permission.READ_SMS] == true) rescanInbox()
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
                readiness = readiness,
                onStorePin = ::storePin,
                gateway = gateway,
                onEnrol = ::enrol,
                onStartGateway = {
                    Gateway.start(applicationContext)
                    gateway = gatewayView()
                },
                onStopGateway = {
                    Gateway.stop(applicationContext)
                    gateway = gatewayView()
                },
            )
        }

        // Re-verify every time the app comes to the foreground and every 15 minutes while it stays there.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    decision = withContext(Dispatchers.Default) { gate.evaluate() }
                    if (decision == GateDecision.Allowed) {
                        ensureSmsAccess()
                        readiness = payoutReadiness()
                        gateway = gatewayView()
                    }
                    // The gateway's status and the payout readiness change on their own (Android binds the
                    // accessibility service some time after the process starts); the gate is re-run every 15 minutes.
                    repeat((REVERIFY_INTERVAL / STATUS_INTERVAL).toInt()) {
                        delay(STATUS_INTERVAL)
                        if (decision == GateDecision.Allowed) {
                            readiness = payoutReadiness()
                            gateway = gatewayView(gateway?.message)
                        }
                    }
                }
            }
        }
    }

    /** SMS ingest needs the SMS permissions; asked for only once the device has passed the integrity gate. */
    private fun ensureSmsAccess() {
        val missing = smsPermissions.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) rescanInbox() else requestSms.launch(missing.toTypedArray())
    }

    private fun payoutReadiness() =
        PayoutReadiness(
            pinStored = Ussd.pinVault(applicationContext).isSet(),
            serviceOn = UssdAccessibilityService.current != null,
            otherServicesOn = otherAccessibilityServices(applicationContext).isNotEmpty(),
        )

    /** Only while the gate allows access; the vault wipes [pin] whether or not it is valid. */
    private fun storePin(pin: CharArray): Boolean {
        if (decision != GateDecision.Allowed) {
            pin.fill('\u0000')
            return false
        }
        val stored = runCatching { Ussd.pinVault(applicationContext).store(pin) }.isSuccess
        readiness = payoutReadiness()
        return stored
    }

    private fun gatewayView(message: String? = null): GatewayView {
        val enrolled = Gateway.state(applicationContext).current()
        return GatewayView(
            serverConfigured = Gateway.api() != null && BuildConfig.COMMAND_PUBLIC_KEY.isNotEmpty(),
            enrolledAs = enrolled?.let { "${it.label} (${it.deviceId.take(8)})" },
            status = Gateway.status,
            message = message,
        )
    }

    /** Enrols with the console's one-time code, off the main thread, and starts the gateway when it worked. */
    private fun enrol(
        code: String,
        label: String,
    ) {
        if (decision != GateDecision.Allowed) return
        val enroller = Gateway.enroller(applicationContext) ?: return
        gateway = gatewayView().copy(busy = true, message = getString(R.string.enrol_working))
        lifecycleScope.launch {
            val outcome = withContext(Dispatchers.IO) { enroller.enrol(code, label) }
            val message =
                when (outcome) {
                    is EnrolmentOutcome.Enrolled -> {
                        Gateway.enrolmentTicket = outcome.ticket
                        Gateway.start(applicationContext)
                        getString(R.string.enrol_done)
                    }
                    is EnrolmentOutcome.Refused -> outcome.message
                }
            gateway = gatewayView(message)
        }
    }

    private fun rescanInbox() {
        val context = applicationContext
        lifecycleScope.launch(Dispatchers.IO) { InboxScanner(context, Sms.ingest(context)).rescan() }
    }

    override fun onStop() {
        super.onStop()
        // Leaving the foreground relocks the app; access requires a fresh check on return.
        decision = null
        readiness = null
        gateway = null
    }

    private companion object {
        val REVERIFY_INTERVAL = 15.minutes
        val STATUS_INTERVAL = 5.seconds
    }
}
