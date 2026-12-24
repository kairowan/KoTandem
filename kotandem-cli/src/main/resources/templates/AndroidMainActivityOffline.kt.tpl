package @pkg@.android.app

import android.app.Activity
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import @pkg@.android.bootstrap.AppContainer
import io.kotandem.offline.cache.FetchPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Project Name: KoTandem
 * Class Name: MainActivity
 * Description: Android 宿主入口页面，演示 Room 离线优先读取与 WorkManager 后台同步调度。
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
            text = "Fetch (Offline Fallback)"
            setOnClickListener { fetchGreeting() }
        }
        val syncButton = Button(this).apply {
            text = "Schedule Background Sync"
            setOnClickListener {
                val id = container.scheduleBackgroundSync()
                statusView.text = "Scheduled WorkManager task: $id"
            }
        }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 96, 48, 48)
            addView(statusView)
            addView(fetchButton)
            addView(syncButton)
        }
        setContentView(layout)
    }

    private fun fetchGreeting() {
        runOnUiThread { statusView.text = "Loading..." }
        scope.launch {
            val message = runCatching {
                container.greetingClient.cachedHello(
                    account = "default",
                    name = "Android",
                    policy = FetchPolicy.NETWORK_FIRST,
                )
            }.fold(
                onSuccess = { value -> "Greeting: ${value ?: "(empty)"}" },
                onFailure = { error -> "Error: ${error.message ?: error::class.simpleName}" },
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
