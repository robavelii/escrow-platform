package et.escrow.ussdmanager.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import et.escrow.ussdmanager.R

/** What the payout setup shows: whether a PIN is stored and whether the accessibility service can run payouts. */
data class PayoutReadiness(
    val pinStored: Boolean,
    val serviceOn: Boolean,
    val otherServicesOn: Boolean,
)

/**
 * Stores the wallet PIN in the vault. The PIN is never shown back: the field is masked, cleared as soon as it is
 * stored, and the screen only ever says whether a PIN is stored.
 */
@Composable
fun PayoutSetup(
    readiness: PayoutReadiness,
    onStorePin: (CharArray) -> Boolean,
) {
    var pin by remember { mutableStateOf("") }
    var invalid by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(stringResource(R.string.pin_title), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(if (readiness.pinStored) R.string.pin_status_set else R.string.pin_status_missing))
        OutlinedTextField(
            value = pin,
            onValueChange = { value -> pin = value.filter(Char::isDigit).take(8) },
            label = { Text(stringResource(R.string.pin_field)) },
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
            singleLine = true,
            isError = invalid,
        )
        if (invalid) Text(stringResource(R.string.pin_invalid), color = MaterialTheme.colorScheme.error)
        Button(onClick = {
            invalid = !onStorePin(pin.toCharArray())
            pin = ""
        }) {
            Text(stringResource(if (readiness.pinStored) R.string.pin_replace else R.string.pin_save))
        }
        if (!readiness.serviceOn) Text(stringResource(R.string.ussd_service_off), color = MaterialTheme.colorScheme.error)
        if (readiness.otherServicesOn) Text(stringResource(R.string.ussd_other_services), color = MaterialTheme.colorScheme.error)
    }
}
