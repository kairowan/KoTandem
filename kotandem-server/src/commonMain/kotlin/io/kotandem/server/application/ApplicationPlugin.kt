package io.kotandem.server.application

import io.kotandem.config.source.ConfigurationSnapshot
import io.kotandem.config.source.ServerSettings
import io.kotandem.core.config.Configuration
import io.kotandem.core.lifecycle.ModuleKey
import io.kotandem.core.lifecycle.Modules
import io.kotandem.core.lifecycle.Plugin
import io.kotandem.core.lifecycle.ResourceRegistry
import io.kotandem.core.lifecycle.Services
import io.kotandem.rpc.call.Bindings
import io.kotandem.rpc.call.RpcInterceptor
import kotlinx.coroutines.CoroutineScope

/**
 * 应用级全栈插件契约；在零反射和原生零额外开销的前提下，将外部能力或框架扩展统一封装为
 * 配置白名单、离线预检、依赖注入模块、托管资源、全局中间件、自动路由与配置热重载的组合单元。
 */
interface ApplicationPlugin<Config : Any> {
    /** 应用内唯一的稳定插件标识，例如 `kotandem.health` 或 `external.stripe`。 */
    val id: String

    /** 插件公开接口的正整数版本，用于依赖最低版本校验。 */
    val apiVersion: Int get() = 1

    /** 必须先于本插件初始化和启动的上游插件标识。 */
    val requires: Set<String> get() = emptySet()

    /** 带最低接口版本要求的上游插件依赖，同时参与拓扑排序。 */
    val minimumVersions: Map<String, Int> get() = emptyMap()

    /** 插件声明的配置文件字段白名单（YAML 路径 -> 配置键），自动参与严格配置加载与 `--check-config` 预检。 */
    val configFields: Map<String, String> get() = emptyMap()

    /** 创建一份新的类型化插件配置对象，供调用方在 `install(plugin) { ... }` 中定制。 */
    fun createConfig(): Config

    /** 在应用拓扑排序后登记本插件的预检规则、DI 模块、托管资源、中间件、路由与重载钩子。 */
    fun PluginContext<Config>.install()
}

/** 一次插件安装期间可见的应用上下文，负责收集该插件贡献的全部扩展点。 */
class PluginContext<Config : Any> internal constructor(
    /** 当前应用生效的配置快照（含环境变量与已声明的插件配置白名单）。 */
    val configuration: Configuration,
    /** 当前插件经过默认构造与 `install { ... }` 定制后的配置实例。 */
    val config: Config,
    /** 当前应用的服务端监听与额度设置。 */
    val server: ServerSettings,
    /** 当前应用持有的协程作用域，供调度器或后台资源插件共享生命周期。 */
    val scope: CoroutineScope,
    private val target: PluginContributions,
) {
    /** 登记离线预检逻辑；在 `--check-config` 与正式启动前均会执行，不建立外部网络连接。 */
    fun validate(check: (Configuration, Config) -> Unit) {
        target.validators.add { check(configuration, config) }
    }

    /** 登记底层生命周期插件；先于所有模块启动，晚于所有模块关闭。 */
    fun lifecycle(plugin: Plugin) {
        target.lifecyclePlugins.add(plugin)
    }

    /** 登记依赖注入工厂与类型化 [ModuleKey]，供其他插件和业务服务直接消费。 */
    fun modules(declare: Modules.() -> Unit) {
        target.modules.add(declare)
    }

    /** 登记依赖模块服务的后台或 IO 资源，在模块装配后按序启动、退出时逆序释放。 */
    fun resources(declare: ResourceRegistry.(Services) -> Unit) {
        target.resources.add(declare)
    }

    /** 登记全局 RPC/HTTP 拦截器中间件，在路由绑定前自动装配。 */
    fun middleware(create: (Services) -> RpcInterceptor) {
        target.middlewares.add(create)
    }

    /** 登记插件自带的 RPC/HTTP 路由（如健康探针、Webhook、管理接口），与业务路由自动合并。 */
    fun routes(bind: Bindings.(Services) -> Unit) {
        target.routes.add(bind)
    }

    /** 登记配置热重载成功后的回调，在应用回调前按插件拓扑顺序触发。 */
    fun onConfigurationReload(apply: suspend (ConfigurationSnapshot) -> Unit) {
        target.reloadHooks.add(apply)
    }
}

/** 汇总所有已安装插件按拓扑顺序贡献的扩展声明。 */
internal class PluginContributions {
    val validators = mutableListOf<() -> Unit>()
    val lifecyclePlugins = mutableListOf<Plugin>()
    val modules = mutableListOf<Modules.() -> Unit>()
    val resources = mutableListOf<ResourceRegistry.(Services) -> Unit>()
    val middlewares = mutableListOf<(Services) -> RpcInterceptor>()
    val routes = mutableListOf<Bindings.(Services) -> Unit>()
    val reloadHooks = mutableListOf<suspend (ConfigurationSnapshot) -> Unit>()
}

/** 绑定了具体配置块的一次应用插件安装项。 */
internal class InstalledApplicationPlugin<Config : Any>(
    val plugin: ApplicationPlugin<Config>,
    private var configure: Config.() -> Unit,
    var explicitlyInstalled: Boolean,
) {
    val id: String get() = plugin.id

    fun overrideConfiguration(next: Config.() -> Unit) {
        configure = next
        explicitlyInstalled = true
    }

    fun applyInto(
        configuration: Configuration,
        server: ServerSettings,
        scope: CoroutineScope,
        contributions: PluginContributions,
    ) {
        val config = plugin.createConfig().apply(configure)
        val context = PluginContext(configuration, config, server, scope, contributions)
        with(plugin) { context.install() }
    }
}

/** 使用类型化配置块声明一个无反射 [ApplicationPlugin]。 */
fun <Config : Any> createApplicationPlugin(
    id: String,
    createConfig: () -> Config,
    apiVersion: Int = 1,
    requires: Set<String> = emptySet(),
    minimumVersions: Map<String, Int> = emptyMap(),
    configFields: Map<String, String> = emptyMap(),
    body: PluginContext<Config>.() -> Unit,
): ApplicationPlugin<Config> {
    validatePluginMetadata(id, apiVersion)
    return object : ApplicationPlugin<Config> {
        override val id: String = id
        override val apiVersion: Int = apiVersion
        override val requires: Set<String> = requires.toSet()
        override val minimumVersions: Map<String, Int> = minimumVersions.toMap()
        override val configFields: Map<String, String> = configFields.toMap()
        override fun createConfig(): Config = createConfig()
        override fun PluginContext<Config>.install() = body()
    }
}

/** 声明一个无需自定义配置对象的无反射 [ApplicationPlugin]。 */
fun createApplicationPlugin(
    id: String,
    apiVersion: Int = 1,
    requires: Set<String> = emptySet(),
    minimumVersions: Map<String, Int> = emptyMap(),
    configFields: Map<String, String> = emptyMap(),
    body: PluginContext<Unit>.() -> Unit,
): ApplicationPlugin<Unit> = createApplicationPlugin(
    id = id,
    createConfig = {},
    apiVersion = apiVersion,
    requires = requires,
    minimumVersions = minimumVersions,
    configFields = configFields,
    body = body,
)

/**
 * 将外部 SDK、第三方 HTTP 客户端或原生库能力封装为标准 KoTandem 插件：
 * 自动提供配置白名单、离线校验、[key] 依赖注入、优雅关闭以及可选的 Webhook/状态路由。
 */
fun <Config : Any, Client : Any> externalServicePlugin(
    id: String,
    key: ModuleKey<Client>,
    createConfig: () -> Config,
    apiVersion: Int = 1,
    requires: Set<String> = emptySet(),
    minimumVersions: Map<String, Int> = emptyMap(),
    configFields: Map<String, String> = emptyMap(),
    dependencies: List<ModuleKey<*>> = emptyList(),
    validate: (Configuration, Config) -> Unit = { _, _ -> },
    close: suspend (Client) -> Unit = {},
    routes: (Bindings.(Client, Services) -> Unit)? = null,
    create: suspend Services.(Configuration, Config) -> Client,
): ApplicationPlugin<Config> = createApplicationPlugin(
    id = id,
    createConfig = createConfig,
    apiVersion = apiVersion,
    requires = requires,
    minimumVersions = minimumVersions,
    configFields = configFields,
) {
    validate(validate)
    val capturedConfig = config
    val capturedConfiguration = configuration
    modules {
        provide(key, *dependencies.toTypedArray(), close = close) {
            create(capturedConfiguration, capturedConfig)
        }
    }
    if (routes != null) {
        this.routes { services ->
            routes(services[key], services)
        }
    }
}

/** 无需自定义配置对象的外部服务插件快捷构造器，直接从 [Configuration] 与上游服务创建客户端。 */
fun <Client : Any> externalServicePlugin(
    id: String,
    key: ModuleKey<Client>,
    apiVersion: Int = 1,
    requires: Set<String> = emptySet(),
    minimumVersions: Map<String, Int> = emptyMap(),
    configFields: Map<String, String> = emptyMap(),
    dependencies: List<ModuleKey<*>> = emptyList(),
    validate: (Configuration) -> Unit = {},
    close: suspend (Client) -> Unit = {},
    routes: (Bindings.(Client, Services) -> Unit)? = null,
    create: suspend Services.(Configuration) -> Client,
): ApplicationPlugin<Unit> = externalServicePlugin(
    id = id,
    key = key,
    createConfig = {},
    apiVersion = apiVersion,
    requires = requires,
    minimumVersions = minimumVersions,
    configFields = configFields,
    dependencies = dependencies,
    validate = { cfg, _ -> validate(cfg) },
    close = close,
    routes = routes,
    create = { cfg, _ -> create(cfg) },
)

/** 合并多个插件声明的配置白名单，拒绝重复的 YAML 路径或冲突的配置键。 */
fun pluginFields(vararg plugins: ApplicationPlugin<*>): Map<String, String> =
    pluginFields(plugins.asList())

/** 合并插件集合声明的配置白名单，拒绝重复的 YAML 路径或冲突的配置键。 */
fun pluginFields(plugins: Iterable<ApplicationPlugin<*>>): Map<String, String> {
    val merged = linkedMapOf<String, String>()
    val settingKeys = mutableSetOf<String>()
    for (plugin in plugins) {
        for ((yamlPath, settingKey) in plugin.configFields) {
            require(yamlPath !in merged) { "Duplicate plugin configuration path: $yamlPath" }
            require(settingKeys.add(settingKey)) { "Duplicate plugin configuration key: $settingKey" }
            merged[yamlPath] = settingKey
        }
    }
    return merged
}

/** 按 `requires` 与 `minimumVersions` 对应用插件执行确定性拓扑排序并校验循环、缺失与最低版本。 */
internal fun orderApplicationPlugins(
    installed: List<InstalledApplicationPlugin<*>>,
    corePluginVersions: Map<String, Int> = emptyMap(),
): List<InstalledApplicationPlugin<*>> {
    val byId = linkedMapOf<String, InstalledApplicationPlugin<*>>()
    for (entry in installed) {
        validatePluginMetadata(entry.plugin.id, entry.plugin.apiVersion)
        require(entry.id !in corePluginVersions) { "Duplicate plugin ID: ${entry.id}" }
        require(byId.put(entry.id, entry) == null) { "Duplicate plugin ID: ${entry.id}" }
    }
    val visited = linkedSetOf<String>()
    val visiting = linkedSetOf<String>()
    val ordered = mutableListOf<InstalledApplicationPlugin<*>>()

    fun visit(entry: InstalledApplicationPlugin<*>) {
        if (entry.id in visited) return
        require(visiting.add(entry.id)) {
            "Plugin dependency cycle: " + (visiting.toList() + entry.id).joinToString(" -> ")
        }
        val plugin = entry.plugin
        val dependencies = (plugin.requires + plugin.minimumVersions.keys).sorted()
        for (depId in dependencies) {
            val requiredVersion = plugin.minimumVersions[depId] ?: 1
            val depApp = byId[depId]
            val depVersion = depApp?.plugin?.apiVersion ?: corePluginVersions[depId]
                ?: throw IllegalArgumentException("Missing plugin: $depId")
            require(requiredVersion in 1..depVersion) {
                "Plugin ${plugin.id} requires $depId API >= $requiredVersion"
            }
            if (depApp != null) visit(depApp)
        }
        visiting.remove(entry.id)
        visited.add(entry.id)
        ordered.add(entry)
    }

    for (entry in byId.values) visit(entry)
    return ordered
}

private fun validatePluginMetadata(id: String, apiVersion: Int) {
    require(id.isNotBlank() && id.none { it.isWhitespace() || it.isISOControl() }) {
        "Invalid plugin ID: $id"
    }
    require(apiVersion > 0) { "Invalid plugin version: $id" }
}
