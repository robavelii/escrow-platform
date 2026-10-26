package et.escrow.ussdmanager.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import et.escrow.ussdmanager.R

/** What the gateway part of the screen shows. */
data class GatewayView(
    /** False when this build was made without a server (no base URL, pins or command key). */
    val serverConfigured: Boolean,
    /** The enrolled device's label and id, or null before enrolment. */
    val enrolledAs: String?,
    val status: String,
    val busy: Boolean = false,
    val message: String? = null,
)

/**
 * Before enrolment: the one-time code from the console (Devices → Issue enrolment code) and a label. After it: whether
 * the gateway runs, with start and stop.
 */
@Composable
fun GatewayPanel(
    view: GatewayView,
    onEnrol: (code: String, label: String) -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(stringResource(R.string.gateway_title), style = MaterialTheme.typography.titleMedium)
        when {
            !view.serverConfigured -> Text(stringResource(R.string.gateway_no_server), color = MaterialTheme.colorScheme.error)
            view.enrolledAs == null -> {
                var code by remember { mutableStateOf("") }
                var label by remember { mutableStateOf("Payment phone") }
                Text(stringResource(R.string.enrol_hint))
                OutlinedTextField(
                    value = code,
                    onValueChange = { value -> code = value.uppercase().filter { it.isLetterOrDigit() || it == '-' }.take(16) },
                    label = { Text(stringResource(R.string.enrol_code)) },
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters),
                    singleLine = true,
                )
                OutlinedTextField(
                    value = label,
                    onValueChange = { label = it.take(60) },
                    label = { Text(stringResource(R.string.enrol_label)) },
                    singleLine = true,
                )
                Button(enabled = !view.busy && code.count(Char::isLetterOrDigit) == 12, onClick = { onEnrol(code, label) }) {
                    Text(stringResource(R.string.enrol_button))
                }
            }
            else -> {
                Text(stringResource(R.string.gateway_enrolled_as, view.enrolledAs))
                Text(view.status, style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onStart) { Text(stringResource(R.string.gateway_start)) }
                    OutlinedButton(onClick = onStop) { Text(stringResource(R.string.gateway_stop)) }
                }
            }
        }
        view.message?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
    }
}
