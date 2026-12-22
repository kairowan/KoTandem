package @pkg@.client.bootstrap

import @pkg@.client.proxy.RemoteGreetingApi
import io.kotandem.client.transport.KoTandemClient
import io.kotandem.config.source.clientEndpoint
import io.kotandem.config.source.environmentValue
import kotlinx.coroutines.runBlocking

/** 使用共享契约生成的代理调用本机服务。 */
fun main(args: Array<String>) {
    require(args.size <= 2) { "Usage: client [port] [name]" }
    val endpoint = clientEndpoint(args.firstOrNull())
    val token = environmentValue("KOTANDEM_TOKEN").orEmpty()
    require(token.matches(Regex("[a-zA-Z0-9_-]{32,128}"))) { "Set KOTANDEM_TOKEN" }
    runBlocking {
        KoTandemClient(endpoint) { token }.use {
            println(RemoteGreetingApi(it).hello(args.getOrNull(1) ?: "KoTandem"))
        }
    }
}
