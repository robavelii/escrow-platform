package et.escrow.ussdmanager.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import et.escrow.ussdmanager.R
import et.escrow.ussdmanager.integrity.GateDecision

/** `null` means the gate has not produced a decision yet, which is treated exactly like a denial. */
@Composable
fun GateScreen(
    decision: GateDecision?,
    showFailureDetails: Boolean,
    testBuild: Boolean = false,
    readiness: PayoutReadiness? = null,
    onStorePin: (CharArray) -> Boolean = { false },
    gateway: GatewayView? = null,
    onEnrol: (String, String) -> Unit = { _, _ -> },
    onStartGateway: () -> Unit = {},
    onStopGateway: () -> Unit = {},
) {
    MaterialTheme {
        Surface(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier.padding(24.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (testBuild) Text(stringResource(R.string.gate_test_build), color = MaterialTheme.colorScheme.error)
                when (decision) {
                    null -> {
                        CircularProgressIndicator()
                        Text(stringResource(R.string.gate_checking))
                    }
                    is GateDecision.Denied -> {
                        Text(stringResource(R.string.gate_denied_title), style = MaterialTheme.typography.headlineSmall)
                        Text(stringResource(R.string.gate_denied_body))
                        if (showFailureDetails) {
                            Text(stringResource(R.string.gate_details_header), style = MaterialTheme.typography.titleSmall)
                            decision.failures.forEach { Text("• $it", style = MaterialTheme.typography.bodySmall) }
                        }
                    }
                    GateDecision.Allowed -> {
                        Text(stringResource(R.string.gate_allowed_title), style = MaterialTheme.typography.headlineSmall)
                        Text(stringResource(R.string.gate_allowed_body))
                        readiness?.let { PayoutSetup(it, onStorePin) }
                        gateway?.let { GatewayPanel(it, onEnrol, onStartGateway, onStopGateway) }
                    }
                }
            }
        }
    }
}
