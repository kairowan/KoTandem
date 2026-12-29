package @pkg@.mobile.ui

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.kotandem.client.transport.isTransient
import io.kotandem.contract.error.KoTandemException
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

private val demoTokenPattern = Regex("[a-zA-Z0-9_-]{32,128}")

/**
 * Project Name: KoTandem
 * Class Name: GreetingState
 * Description: 在页面的协程作用域内串行处理操作，仅向界面提供可安全展示的结果。
 */
internal class GreetingState(private val scope: CoroutineScope) {
    // 凭证只存在于当前页面，不进入可恢复状态。
    val input = TextFieldState()
    val token: String get() = input.text.toString().trim()
    val canSubmit: Boolean get() = !busy && demoTokenPattern.matches(token)

    var busy by mutableStateOf(false)
        private set
    var message by mutableStateOf("Start ./build.sh run and enter the same local token.")
        private set

    /** 在 UI 线程调用。操作期间忽略重复点击，取消时保留上次结果。 */
    fun submit(action: suspend () -> String) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                message = action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: KoTandemException) {
                message = when {
                    failure is RpcFailure && failure.error == RpcError.UNAUTHENTICATED ->
                        "Check that the token matches KOTANDEM_TOKEN."
                    failure.isTransient() -> "Server unavailable. Check ./build.sh run and retry."
                    else -> "Request failed. Check the local server."
                }
            } catch (_: Exception) {
                message = "Operation failed. Check the server and local storage."
            } finally {
                busy = false
            }
        }
    }
}
