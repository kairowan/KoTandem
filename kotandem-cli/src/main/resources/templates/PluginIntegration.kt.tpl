package @pkg@.server.plugin

import io.kotandem.core.config.InvalidSetting
import io.kotandem.core.lifecycle.ModuleKey
import io.kotandem.server.application.ApplicationPlugin
import io.kotandem.server.application.externalServicePlugin

/** 封装外部 @name@ 服务或三方 SDK 的客户端门面；在此替换真实连接、HTTP 客户端或原生绑定。 */
class @Name@Client(
    val endpoint: String,
    val timeoutMillis: Long,
) : AutoCloseable {
    var closed: Boolean = false
        private set

    override fun close() {
        closed = true
    }
}

/** @Name@Plugin 的代码侧可定制配置项。 */
class @Name@PluginConfig {
    var timeoutMillis: Long = 5_000L
}

/** 在 DI 容器中取得 [@Name@Client] 的稳定键。 */
val @name@ClientKey: ModuleKey<@Name@Client> = ModuleKey("external.@name@")

/**
 * 外部 @name@ 集成插件：声明严格配置白名单、离线预检、DI 注入与优雅关闭。
 * 在 `kotandemApplication(args, plugins = listOf(@Name@Plugin))` 中注册即可自动启用。
 */
val @Name@Plugin: ApplicationPlugin<@Name@PluginConfig> = externalServicePlugin(
    id = "external.@name@",
    key = @name@ClientKey,
    createConfig = ::@Name@PluginConfig,
    configFields = mapOf(
        "@name@.endpoint" to "@UPPER@_ENDPOINT",
    ),
    validate = { cfg, pluginCfg ->
        val endpoint = cfg["@UPPER@_ENDPOINT"]
        if (endpoint.isNullOrBlank() || !(endpoint.startsWith("https://") || endpoint.startsWith("http://"))) {
            throw InvalidSetting("@UPPER@_ENDPOINT")
        }
        if (pluginCfg.timeoutMillis <= 0) {
            throw InvalidSetting("@UPPER@_TIMEOUT")
        }
    },
    close = { client -> client.close() },
) { cfg, pluginCfg ->
    @Name@Client(
        endpoint = cfg["@UPPER@_ENDPOINT"]!!,
        timeoutMillis = pluginCfg.timeoutMillis,
    )
}
