package @pkg@.mobile.bootstrap

import androidx.compose.ui.window.ComposeUIViewController
import @pkg@.mobile.ui.GreetingApp
import platform.UIKit.UIViewController

/** 供 Swift 入口挂载与 Android 相同的 Compose 页面。 */
fun mainViewController(): UIViewController = ComposeUIViewController {
    GreetingApp("http://127.0.0.1:@port@", "iOS")
}
