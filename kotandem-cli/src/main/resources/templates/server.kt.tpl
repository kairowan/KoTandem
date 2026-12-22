package @pkg@.server.bootstrap

import @pkg@.server.routing.bindGreetingApi
import io.kotandem.config.source.demoToken
import io.kotandem.core.context.Principal
import io.kotandem.server.application.kotandemApplication

/** 注册生成的工厂与业务路由，演示凭证只允许本地使用。 */
fun main(args: Array<String>) = kotandemApplication(args) {
    val token = configuration.demoToken(server)
    install { installGeneratedModules() }
    routes(authenticate = { if (it == token) Principal("demo") else null }) { services ->
        bindGreetingApi { services[greetingKey] }
    }
}
