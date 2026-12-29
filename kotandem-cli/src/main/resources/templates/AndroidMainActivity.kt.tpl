package @pkg@.android.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import @pkg@.mobile.ui.GreetingApp

/**
 * Project Name: KoTandem
 * Class Name: MainActivity
 * Description: 从 Android 模拟器连接本机服务，承载共享 Compose 页面。
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { GreetingApp("http://127.0.0.1:@port@", "Android") }
    }
}
