package @pkg@.android.bootstrap

import android.content.Context
import @pkg@.client.sdk.GreetingClient

/**
 * Project Name: KoTandem
 * Class Name: AppContainer
 * Description: 为 Android 宿主应用装配共享 KMP 客户端与默认开发服务地址。
 */
class AppContainer(
    @Suppress("UNUSED_PARAMETER") context: Context,
    val baseUrl: String = DEFAULT_BASE_URL,
    tokenProvider: suspend () -> String? = { null },
) : AutoCloseable {
    val greetingClient: GreetingClient = GreetingClient(
        baseUrl = baseUrl,
        tokenProvider = tokenProvider,
    )

    override fun close() {
        greetingClient.close()
    }

    companion object {
        // Android 模拟器通过 10.0.2.2 访问宿主机本地后端；真机调试可改为 adb reverse 的 127.0.0.1。
        const val DEFAULT_BASE_URL: String = "http://10.0.2.2:8080"
    }
}
