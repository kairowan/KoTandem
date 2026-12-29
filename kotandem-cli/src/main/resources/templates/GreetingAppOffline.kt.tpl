package @pkg@.mobile.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import @pkg@.client.sdk.GreetingClient
import io.kotandem.offline.cache.FetchPolicy
import io.kotandem.offline.store.InMemoryLocalStore
import io.kotandem.offline.store.LocalStore

/** 服务、平台或存储切换时重建整个页面，避免旧请求更新新页面。 */
@Composable
fun GreetingApp(
    baseUrl: String,
    platform: String,
    store: LocalStore = remember(baseUrl, platform) { InMemoryLocalStore() },
    scheduleSync: (suspend (String) -> Unit)? = null,
): Unit = key(baseUrl, platform, store) {
    val scope = rememberCoroutineScope()
    val state = remember { GreetingState(scope) }
    val client = remember { GreetingClient(baseUrl, tokenProvider = { state.token }, store = store) }
    DisposableEffect(client) { onDispose { client.close() } }

    GreetingScreen(
        state = state,
        endpoint = "$platform · $baseUrl",
        onCall = {
            state.submit { client.cachedHello("demo", platform, FetchPolicy.NETWORK_ONLY) ?: "No greeting" }
        },
    ) {
        OutlinedButton(
            onClick = { state.submit { client.lastGreeting("demo", platform) ?: "No cached greeting" } },
            enabled = !state.busy,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Read cached greeting")
        }
        if (scheduleSync != null) {
            TextButton(
                onClick = {
                    state.submit {
                        scheduleSync(state.token)
                        "Background refresh scheduled"
                    }
                },
                enabled = state.canSubmit,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Save token in Keystore and sync")
            }
        }
    }
}
