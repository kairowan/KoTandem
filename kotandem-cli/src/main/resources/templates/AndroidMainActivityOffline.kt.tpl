package @pkg@.android.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import @pkg@.android.bootstrap.AppContainer
import @pkg@.mobile.ui.GreetingApp

/**
 * Project Name: KoTandem
 * Class Name: MainActivity
 * Description: 为共享 Compose 页面提供 Android 的 Room 缓存与后台刷新入口。
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val container = remember { AppContainer(applicationContext) }
            DisposableEffect(container) { onDispose { container.close() } }
            GreetingApp(
                baseUrl = container.baseUrl,
                platform = "Android",
                store = container.localStore,
                scheduleSync = container::scheduleBackgroundSync,
            )
        }
    }
}
