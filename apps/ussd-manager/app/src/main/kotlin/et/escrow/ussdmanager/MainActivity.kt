package et.escrow.ussdmanager

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import et.escrow.ussdmanager.integrity.AndroidIntegrity
import et.escrow.ussdmanager.integrity.GateDecision
import et.escrow.ussdmanager.integrity.IntegrityGate
import et.escrow.ussdmanager.ui.GateScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.minutes

class MainActivity : ComponentActivity() {
    private lateinit var gate: IntegrityGate
    private var decision by mutableStateOf<GateDecision?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // No screenshots, screen recording, or previews in the recents screen.
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        gate = AndroidIntegrity.gate(applicationContext)

        setContent { GateScreen(decision, showFailureDetails = BuildConfig.DEBUG) }

        // Re-verify every time the app comes to the foreground and every 15 minutes while it stays there.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    decision = withContext(Dispatchers.Default) { gate.evaluate() }
                    delay(REVERIFY_INTERVAL)
                }
            }
        }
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
