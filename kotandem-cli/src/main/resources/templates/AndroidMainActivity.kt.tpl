package @pkg@.android.app

import android.app.Activity
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import @pkg@.android.bootstrap.AppContainer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Project Name: KoTandem
 * Class Name: MainActivity
 * Description: Android 宿主入口页面，演示通过共享 KMP 客户端调用原生后端并展示结果。
 */
class MainActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var container: AppContainer
    private lateinit var statusView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        container = AppContainer(applicationContext)

        statusView = TextView(this).apply {
            text = "Ready (${container.baseUrl})"
            textSize = 16f
        }
        val fetchButton = Button(this).apply {
            text = "Call Backend"
            setOnClickListener { fetchGreeting() }
        }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 96, 48, 48)
            addView(statusView)
            addView(fetchButton)
        }
        setContentView(layout)
    }

    private fun fetchGreeting() {
        runOnUiThread { statusView.text = "Loading..." }
        scope.launch {
            val message = runCatching { container.greetingClient.hello("Android") }
                .fold(
                    onSuccess = { "Server: $it" },
                    onFailure = { "Error: ${it.message ?: it::class.simpleName}" },
                )
            runOnUiThread { statusView.text = message }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        if (::container.isInitialized) container.close()
        super.onDestroy()
    }
}
