package @pkg@.mobile.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import @pkg@.client.sdk.GreetingClient

/** 页面离开组合或切换服务时，一并取消请求、释放客户端并清空输入。 */
@Composable
fun GreetingApp(baseUrl: String, platform: String): Unit = key(baseUrl, platform) {
    val scope = rememberCoroutineScope()
    val state = remember { GreetingState(scope) }
    val client = remember { GreetingClient(baseUrl) { state.token } }
    DisposableEffect(client) { onDispose { client.close() } }

    GreetingScreen(
        state = state,
        endpoint = "$platform · $baseUrl",
        onCall = { state.submit { client.hello(platform) } },
    )
}
