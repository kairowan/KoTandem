package @pkg@.server.bootstrap

import @pkg@.server.routing.bindGreetingApi
import io.kotandem.config.database.postgresFields
import io.kotandem.config.source.demoToken
import io.kotandem.core.context.Principal
import io.kotandem.server.application.HealthPlugin
import io.kotandem.server.application.KoTandemApplication
import io.kotandem.server.application.LiveSyncPlugin
import io.kotandem.server.application.kotandemApplication

/** 注册内置健康检查与实时同步插件、生成的工厂及业务路由，启用数据源配置键并保留离线预检。 */
fun main(args: Array<String>) = startServer(args) {}

internal fun startServer(args: Array<String>, transport: KoTandemApplication.() -> Unit) = kotandemApplication(
    args = args,
    fields = postgresFields,
    plugins = listOf(HealthPlugin, LiveSyncPlugin),
) {
    transport()
    val token = configuration.demoToken(server)
    install { installGeneratedModules() }
    routes(authenticate = { if (it == token) Principal("demo") else null }) { services ->
        bindGreetingApi { services[greetingKey] }
    }
}
