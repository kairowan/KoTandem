package @pkg@.mobile.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

@Composable
internal fun GreetingScreen(
    state: GreetingState,
    endpoint: String,
    onCall: () -> Unit,
    secondaryActions: @Composable () -> Unit = {},
) {
    MaterialTheme {
        Surface(Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text("@name@", style = MaterialTheme.typography.headlineLarge)
                Text(endpoint, style = MaterialTheme.typography.bodyMedium)
                OutlinedSecureTextField(
                    state = state.input,
                    label = { Text("KOTANDEM_TOKEN") },
                    supportingText = { Text("32–128 characters · letters, digits, _ or -") },
                    enabled = !state.busy,
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(onClick = onCall, enabled = state.canSubmit, modifier = Modifier.fillMaxWidth()) {
                    Text("Call backend")
                }
                Text(
                    text = if (state.busy) "Working…" else state.message,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
                secondaryActions()
            }
        }
    }
}
