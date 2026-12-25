package io.kotandem.client.transport

import io.kotandem.contract.codec.TandemPluginSpec

/**
 * 与服务端 `ApplicationPlugin` 对称的客户端功能插件契约；支持类型化配置块、拓扑依赖校验、
 * 统一请求头注入、传输配置与请求拦截器，无反射且可在全平台 KMP 客户端共用。
 */
interface ClientFeaturePlugin<Config : Any> {
    /** 客户端内唯一的稳定插件标识。 */
    val id: String

    /** 插件公开接口的正整数版本，用于依赖最低版本校验。 */
    val apiVersion: Int get() = 1

    /** 必须先于本插件装配的上游客户端插件标识。 */
    val requires: Set<String> get() = emptySet()

    /** 带最低版本要求的上游客户端插件依赖，同时参与拓扑排序。 */
    val minimumVersions: Map<String, Int> get() = emptyMap()

    /** 创建类型化配置对象，供 `install(plugin) { ... }` 定制。 */
    fun createConfig(): Config

    /** 在拓扑排序后向 [ClientPluginContext] 登记客户端拦截器、请求头与传输选项。 */
    fun ClientPluginContext<Config>.install()
}

/** 一次客户端插件安装期间可见的配置上下文。 */
class ClientPluginContext<Config : Any> internal constructor(
    /** 当前插件经过默认构造与 `install { ... }` 定制后的配置实例。 */
    val config: Config,
    private val clientConfig: ClientConfig,
) {
    /** 登记一个请求/响应拦截器，按插件拓扑顺序执行。 */
    fun intercept(plugin: ClientPlugin) {
        clientConfig.plugin(plugin)
    }

    /** 为每次网络尝试动态附加自定义请求头；[provider] 返回 null 时跳过。 */
    fun header(name: String, provider: suspend (ClientRequest) -> String?) {
        clientConfig.plugin { request, next ->
            provider(request)?.let { request.header(name, it) }
            next()
        }
    }

    /** 调整底层 [ClientConfig] 传输设置（如超时、压缩、内容格式或路由前缀）。 */
    fun configure(block: ClientConfig.() -> Unit) {
        clientConfig.block()
    }
}

/** 绑定配置块的一次客户端功能插件安装项。 */
internal class InstalledClientFeaturePlugin<Config : Any>(
    val plugin: ClientFeaturePlugin<Config>,
    private val configure: Config.() -> Unit,
) {
    val id: String get() = plugin.id

    fun applyInto(clientConfig: ClientConfig) {
        val cfg = plugin.createConfig().apply(configure)
        val context = ClientPluginContext(cfg, clientConfig)
        with(plugin) { context.install() }
    }
}

/** 使用类型化配置块声明一个无反射 [ClientFeaturePlugin]。 */
fun <Config : Any> createClientPlugin(
    id: String,
    createConfig: () -> Config,
    apiVersion: Int = 1,
    requires: Set<String> = emptySet(),
    minimumVersions: Map<String, Int> = emptyMap(),
    body: ClientPluginContext<Config>.() -> Unit,
): ClientFeaturePlugin<Config> {
    validateClientPluginMetadata(id, apiVersion)
    return object : ClientFeaturePlugin<Config> {
        override val id: String = id
        override val apiVersion: Int = apiVersion
        override val requires: Set<String> = requires.toSet()
        override val minimumVersions: Map<String, Int> = minimumVersions.toMap()
        override fun createConfig(): Config = createConfig()
        override fun ClientPluginContext<Config>.install() = body()
    }
}

/** 声明一个无需自定义配置对象的无反射 [ClientFeaturePlugin]。 */
fun createClientPlugin(
    id: String,
    apiVersion: Int = 1,
    requires: Set<String> = emptySet(),
    minimumVersions: Map<String, Int> = emptyMap(),
    body: ClientPluginContext<Unit>.() -> Unit,
): ClientFeaturePlugin<Unit> = createClientPlugin(
    id = id,
    createConfig = {},
    apiVersion = apiVersion,
    requires = requires,
    minimumVersions = minimumVersions,
    body = body,
)

/** 依据共享 [TandemPluginSpec] 构造对称的客户端协议头插件，自动在每次请求发送约定的非保留请求头。 */
fun tandemHeaderClientPlugin(
    spec: TandemPluginSpec,
    requires: Set<String> = emptySet(),
    value: suspend (ClientRequest) -> String?,
): ClientFeaturePlugin<Unit> {
    val headerName = requireNotNull(spec.headerName) { "TandemPluginSpec ${spec.id} requires a headerName" }
    return createClientPlugin(
        id = spec.id,
        apiVersion = spec.apiVersion,
        requires = requires,
    ) {
        header(headerName, value)
    }
}

/** 按 `requires` 与 `minimumVersions` 对客户端插件执行确定性拓扑排序并校验循环、缺失与版本。 */
internal fun orderClientPlugins(
    installed: List<InstalledClientFeaturePlugin<*>>,
): List<InstalledClientFeaturePlugin<*>> {
    val byId = linkedMapOf<String, InstalledClientFeaturePlugin<*>>()
    for (entry in installed) {
        validateClientPluginMetadata(entry.plugin.id, entry.plugin.apiVersion)
        require(byId.put(entry.id, entry) == null) { "Duplicate client plugin ID: ${entry.id}" }
    }
    val visited = linkedSetOf<String>()
    val visiting = linkedSetOf<String>()
    val ordered = mutableListOf<InstalledClientFeaturePlugin<*>>()

    fun visit(entry: InstalledClientFeaturePlugin<*>) {
        if (entry.id in visited) return
        require(visiting.add(entry.id)) {
            "Client plugin dependency cycle: " + (visiting.toList() + entry.id).joinToString(" -> ")
        }
        val plugin = entry.plugin
        val dependencies = (plugin.requires + plugin.minimumVersions.keys).sorted()
        for (depId in dependencies) {
            val requiredVersion = plugin.minimumVersions[depId] ?: 1
            val dep = byId[depId] ?: throw IllegalArgumentException("Missing client plugin: $depId")
            require(requiredVersion > 0 && dep.plugin.apiVersion >= requiredVersion) {
                "Client plugin ${plugin.id} requires $depId API >= $requiredVersion"
            }
            visit(dep)
        }
        visiting.remove(entry.id)
        visited.add(entry.id)
        ordered.add(entry)
    }

    for (entry in byId.values) visit(entry)
    return ordered
}

private fun validateClientPluginMetadata(id: String, apiVersion: Int) {
    require(id.isNotBlank() && id.none { it.isWhitespace() || it.isISOControl() }) {
        "Invalid client plugin ID: $id"
    }
    require(apiVersion > 0) { "Invalid client plugin version: $id" }
}
