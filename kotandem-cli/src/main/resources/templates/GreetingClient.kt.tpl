package @pkg@.client.sdk

import @pkg@.client.proxy.RemoteGreetingApi
import io.kotandem.client.transport.KoTandemClient

/**
 * Project Name: KoTandem
 * Class Name: GreetingClient
 * Description: 为 Android、iOS 与桌面端提供共享的问候调用门面，隐藏传输与代理装配细节。
 */
class GreetingClient(
    baseUrl: String,
    tokenProvider: suspend () -> String?,
) : AutoCloseable {
    private val transport = KoTandemClient(baseUrl) { tokenProvider() }
    private val greetings = RemoteGreetingApi(transport)

    /** 使用共享契约发起一次问候调用；取消和网络失败原样向调用方传播。 */
    suspend fun hello(name: String): String = greetings.hello(name)

    /** 释放底层 HTTP 客户端资源。 */
    override fun close() {
        transport.close()
    }
}
