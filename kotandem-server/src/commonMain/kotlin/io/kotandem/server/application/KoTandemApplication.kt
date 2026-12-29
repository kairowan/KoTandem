package io.kotandem.server.application

import io.kotandem.config.source.ConfigurationReloadResult
import io.kotandem.config.source.ConfigurationSnapshot
import io.kotandem.config.source.ReloadableConfiguration
import io.kotandem.config.source.ServerSettings
import io.kotandem.config.source.environmentValue
import io.kotandem.config.source.serverFields
import io.kotandem.contract.response.RawResponseCodec
import io.kotandem.contract.response.ResponseCodec
import io.kotandem.core.config.Configuration
import io.kotandem.core.config.InvalidSetting
import io.kotandem.core.context.Principal
import io.kotandem.core.lifecycle.Modules
import io.kotandem.core.lifecycle.Plugin
import io.kotandem.core.lifecycle.ResourceRegistry
import io.kotandem.core.lifecycle.Services
import io.kotandem.core.lifecycle.moduleOrder
import io.kotandem.core.lifecycle.pluginOrder
import io.kotandem.core.lifecycle.withModules
import io.kotandem.core.lifecycle.withPlugins
import io.kotandem.rpc.call.Bindings
import io.kotandem.server.transport.EngineOverride
import io.kotandem.server.transport.kotandem
import io.kotandem.server.transport.toServerLimits
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Project Name: KoTandem
 * Class Name: KoTandemApplication
 * Description: 收集应用的模块、插件和资源声明，预检只验证依赖图，正式启动时管理资源生命周期。
 */
class KoTandemApplication internal constructor(
    initialConfiguration: Configuration,
    initialServer: ServerSettings,
    val scope: CoroutineScope,
) {
    private val initialConfiguration: Configuration = initialConfiguration
    private var reloadable: ReloadableConfiguration? = null

    /** 当前正式入口使用的配置快照；重载成功后读取到新的冻结配置，旧快照保持不可变。 */
    val configuration: Configuration get() = reloadable?.snapshot?.configuration ?: initialConfiguration

    /** 当前生效的服务端设置；可由 [server] DSL 在启动前覆盖。 */
    var server: ServerSettings = initialServer
        private set
    private var serverConfigured = false
    private var launched = false
    private var pollingIntervalMillis: Long? = null
    private var pollingApply: (suspend (ConfigurationSnapshot) -> Unit)? = null

    private val modules = mutableListOf<Modules.() -> Unit>()
    private val plugins = mutableListOf<Plugin>()
    private val applicationPlugins = linkedMapOf<String, InstalledApplicationPlugin<*>>()
    private val pluginContributions = PluginContributions()
    private val applicationResources = ApplicationResources()
    private var action: (suspend Services.() -> Unit)? = null

    /** 应用入口当前配置的默认响应编解码器，使用自定义 start 的入口可把它传给 kotandem。 */
    var defaultResponseCodec: ResponseCodec = RawResponseCodec
        private set
    private var summary: (List<String>) -> String = { ids ->
        buildJsonObject {
            put("event", "config.valid")
            put("environment", configuration.environment)
            put("port", server.port)
            put("modules", JsonArray(ids.map { JsonPrimitive(it) }))
        }.toString()
    }

    /** 当前配置版本；通过正式入口创建的应用从 1 开始，未附加可用于重载的配置时保持 1。 */
    val configurationRevision: Long get() = reloadable?.snapshot?.revision ?: 1

    /** 成功重载并提交配置后发出的通知；未附加可重载配置时为空流。 */
    val configurationChanges: Flow<ConfigurationSnapshot> get() = reloadable?.changes ?: emptyFlow()

    /** 登记工厂声明。连接和其他外部资源仅在工厂中创建。 */
    fun install(module: Modules.() -> Unit) {
        modules.add(module)
    }

    /** 插件先于模块启动，晚于模块关闭。 */
    fun install(plugin: Plugin) {
        check(!launched) { "Application already launched" }
        plugins.add(plugin)
    }

    /**
     * 安装应用级全栈插件并可选定制其配置块。
     * 若插件已通过 `kotandemApplication(plugins = ...)` 预登记，此处会更新其配置块而非报重复安装。
     */
    @Suppress("UNCHECKED_CAST")
    fun <Config : Any> install(plugin: ApplicationPlugin<Config>, configure: Config.() -> Unit = {}) {
        check(!launched) { "Application already launched" }
        val existing = applicationPlugins[plugin.id]
        if (existing != null) {
            require(!existing.explicitlyInstalled && existing.plugin === plugin) {
                "Duplicate plugin ID: ${plugin.id}"
            }
            (existing as InstalledApplicationPlugin<Config>).overrideConfiguration(configure)
            return
        }
        applicationPlugins[plugin.id] = InstalledApplicationPlugin(plugin, configure, explicitlyInstalled = true)
    }

    internal fun preinstall(plugin: ApplicationPlugin<*>) {
        require(plugin.id !in applicationPlugins) { "Duplicate plugin ID: ${plugin.id}" }
        @Suppress("UNCHECKED_CAST")
        val typed = plugin as ApplicationPlugin<Any>
        applicationPlugins[plugin.id] = InstalledApplicationPlugin(typed, {}, explicitlyInstalled = false)
    }

    /** 将所有已安装应用插件声明的全局中间件按拓扑顺序注册到 [bindings]。 */
    fun applyPluginMiddleware(bindings: Bindings, services: Services) {
        for (factory in pluginContributions.middlewares) {
            bindings.middleware(factory(services))
        }
    }

    /** 将所有已安装应用插件声明的路由按拓扑顺序绑定到 [bindings]；供自定义 `start` 入口复用。 */
    fun bindPluginRoutes(bindings: Bindings, services: Services) {
        for (register in pluginContributions.routes) {
            bindings.register(services)
        }
    }

    /**
     * 追加资源声明。资源在全部模块工厂可用后、入口运行前按声明顺序启动，退出或失败时逆序关闭；
     * 资源工厂可以读取模块服务，因此这些声明不参与离线配置预检。
     */
    fun resources(configure: ResourceRegistry.(Services) -> Unit) {
        applicationResources.add(configure)
    }

    /** 配置没有在共享契约声明响应格式的过程使用的应用级默认编解码器。 */
    fun responses(configure: ResponseDefaults.() -> Unit) {
        defaultResponseCodec = ResponseDefaults().apply(configure).codec
    }

    /** 定制预检输出，只传递已验证的模块标识。 */
    fun preview(render: (List<String>) -> String) {
        summary = render
    }

    @OptIn(io.ktor.utils.io.InternalAPI::class)
    private var selectedEngine: EngineOverride? = null

    /** 由可选 Native 传输在启动前登记。预检不会绑定套接字。 */
    @io.ktor.utils.io.InternalAPI
    fun engine(transport: EngineOverride) {
        check(!launched && selectedEngine == null) { "Duplicate or late engine registration" }
        selectedEngine = transport
    }

    /** 自定义运行入口，用于需要协同管理监听器或后台任务的应用。 */
    fun start(run: suspend Services.() -> Unit) {
        check(action == null) { "Duplicate application entry point" }
        action = run
    }

    /** 在启动前调整监听与额度设置；工厂与校验规则与配置文件一致，只能调用一次。 */
    fun server(configure: ServerDsl.() -> Unit) {
        check(!serverConfigured) { "Duplicate server configuration block" }
        server = ServerDsl(server).apply(configure).toServerSettings(configuration)
        serverConfigured = true
    }

    /**
     * 重新读取正式入口的 `--config` 文件和 `KOTANDEM_CONFIG` 指定的配置。
     *
     * [apply] 在候选配置通过字段校验后、快照提交前运行，用于动态更新或构建新资源；抛
     * [InvalidSetting] 会在结果中返回安全字段名，抛其他异常返回 `CONFIG_APPLY`，两种情况都保留旧快照。
     * 该 API 只负责配置快照与回调事务，不自动重建监听器、数据库或线程池；这些资源由应用回调负责替换并在
     * 失败时保留旧资源。定时轮询由 [watchConfiguration] 显式启用。
     */
    suspend fun tryReloadConfiguration(
        apply: suspend (ConfigurationSnapshot) -> Unit = {},
    ): ConfigurationReloadResult {
        val current = reloadable ?: error("Configuration reload unavailable")
        return current.tryReload { snapshot ->
            for (hook in pluginContributions.reloadHooks) hook(snapshot)
            apply(snapshot)
        }
    }

    /**
     * 配置正式入口在运行期间按 [intervalMillis] 轮询并应用 [apply]；只能在启动前登记一次。
     *
     * 轮询只在正常启动路径启用，`--check-config` 不会启动后台任务。重载失败保留旧快照，下一轮继续；
     * 应用回调仍需保证资源重建失败时旧资源可用。服务关闭时轮询协程随应用作用域退出。
     */
    fun watchConfiguration(
        intervalMillis: Long,
        apply: suspend (ConfigurationSnapshot) -> Unit = {},
    ) {
        require(intervalMillis in 1..3_600_000) { "Invalid configuration polling interval" }
        check(!launched) { "Application already launched" }
        check(pollingIntervalMillis == null) { "Duplicate configuration watch" }
        pollingIntervalMillis = intervalMillis
        pollingApply = apply
    }

    internal fun attachReloadable(source: ReloadableConfiguration) {
        check(reloadable == null) { "Configuration reload already attached" }
        reloadable = source
    }

    /** 启动标准 RPC 服务，自动装配插件中间件、插件路由、静态资源托管与开发控制台 UI。 */
    fun routes(authenticate: suspend (String) -> Principal?, bind: Bindings.(Services) -> Unit) {
        start {
            val services = this
            val staticConfig = runCatching { services[io.kotandem.server.plugin.StaticFilesConfigKey] }.getOrNull()
            val devStudio = runCatching { services[io.kotandem.server.plugin.DevStudioConfigKey] }.getOrNull()
            val devUi = if (devStudio != null && devStudio.enableUi) devStudio.uiPath to devStudio.path else null
            kotandem(
                port = server.port,
                host = server.host,
                maxRequestBytes = server.maxRequestBytes,
                authenticate = authenticate,
                limits = server.toServerLimits(),
                defaultResponseCodec = defaultResponseCodec,
                staticFiles = staticConfig,
                devStudioUi = devUi,
                onReady = { writeEvent("""{"event":"server.ready","port":$it}""") },
            ) {
                applyPluginMiddleware(this, services)
                bindPluginRoutes(this, services)
                bind(services)
            }
        }
    }

    @OptIn(io.ktor.utils.io.InternalAPI::class)
    internal suspend fun launch(checkOnly: Boolean) {
        launched = true
        val entry = checkNotNull(action) { "Missing application entry point" }
        val coreVersions = plugins.associate { it.id to it.apiVersion }
        val orderedPlugins = orderApplicationPlugins(applicationPlugins.values.toList(), coreVersions)
        for (installed in orderedPlugins) {
            installed.applyInto(configuration, server, scope, pluginContributions)
        }
        for (validate in pluginContributions.validators) {
            validate()
        }
        val allLifecyclePlugins = pluginContributions.lifecyclePlugins + plugins
        val declare: Modules.() -> Unit = {
            pluginContributions.modules.forEach { it() }
            modules.forEach { it() }
        }
        if (checkOnly) {
            pluginOrder(allLifecyclePlugins)
            writeEvent(summary(moduleOrder(declare)))
        } else {
            val mergedResources = ApplicationResources()
            pluginContributions.resources.forEach { mergedResources.add(it) }
            val runWithAppResources: suspend Services.() -> Unit = {
                val services = this
                applicationResources.use(services) {
                    coroutineScope {
                        val watcher = startWatcher(this)
                        try {
                            val engine = selectedEngine
                            if (engine == null) entry(services) else withContext(engine) { entry(services) }
                        } finally {
                            watcher?.cancel()
                        }
                    }
                }
            }
            withPlugins(allLifecyclePlugins) {
                withModules(declare) {
                    val services = this
                    mergedResources.use(services) {
                        runWithAppResources(services)
                    }
                }
            }
        }
    }

    private fun startWatcher(owner: CoroutineScope): Job? {
        val interval = pollingIntervalMillis ?: return null
        val appApply = checkNotNull(pollingApply)
        return checkNotNull(reloadable).startPolling(
            owner,
            interval,
            onFailure = { failure ->
                writeEvent("""{"event":"config.reload.failed","revision":${failure.revision},"key":"${failure.key}"}""")
            },
            apply = { snapshot ->
                for (hook in pluginContributions.reloadHooks) hook(snapshot)
                appApply(snapshot)
            },
        )
    }
}

private fun writeEvent(line: String) {
    // 和监控共用标准输出，Native 端将换行与正文合并为一次写入。
    print("$line\n")
    flushApplicationOutput()
}

/** 在调用方协程作用域内运行应用与插件装配，便于无进程退出、无临时文件的跨平台单测与嵌入式启动。 */
suspend fun runApplication(
    configuration: Configuration,
    server: ServerSettings = ServerSettings(configuration),
    plugins: List<ApplicationPlugin<*>> = emptyList(),
    checkOnly: Boolean = false,
    configure: KoTandemApplication.() -> Unit,
) = coroutineScope {
    KoTandemApplication(configuration, server, this)
        .also { app -> for (plugin in plugins) app.preinstall(plugin) }
        .apply(configure)
        .launch(checkOnly)
}

/** 解析 --config、--check-config 和可选端口；自动合并 [plugins] 声明的配置白名单并在双端共享同一入口契约。 */
fun kotandemApplication(
    args: Array<String> = emptyArray(),
    fields: Map<String, String> = emptyMap(),
    plugins: List<ApplicationPlugin<*>> = emptyList(),
    configure: KoTandemApplication.() -> Unit,
) {
    try {
        var path: String? = null
        var port: String? = null
        var checkOnly = false
        val parameters = args.iterator()
        while (parameters.hasNext()) {
            val arg = parameters.next()
            when {
                arg == "--check-config" && !checkOnly -> checkOnly = true
                arg == "--config" && path == null && parameters.hasNext() -> path = parameters.next()
                !arg.startsWith("--") && port == null -> port = arg
                else -> throw InvalidSetting("ARGUMENTS")
            }
        }
        val extraFields = linkedMapOf<String, String>()
        val extraSettingKeys = mutableSetOf<String>()
        for ((yamlPath, settingKey) in fields) {
            require(yamlPath !in serverFields && settingKey !in serverFields.values) { "Duplicate configuration field" }
            require(extraFields.put(yamlPath, settingKey) == null && extraSettingKeys.add(settingKey)) {
                "Duplicate configuration field"
            }
        }
        for ((yamlPath, settingKey) in pluginFields(plugins)) {
            require(yamlPath !in serverFields && settingKey !in serverFields.values) { "Duplicate configuration field" }
            require(extraFields.put(yamlPath, settingKey) == null && extraSettingKeys.add(settingKey)) {
                "Duplicate configuration field"
            }
        }
        val reloadable = ReloadableConfiguration.load(
            fields = serverFields + extraFields,
            environment = ::environmentValue,
            path = path ?: environmentValue("KOTANDEM_CONFIG"),
            validate = { ServerSettings(it, port) },
        )
        val source = reloadable.snapshot.configuration
        val settings = ServerSettings(source, port)
        runBlocking {
            KoTandemApplication(source, settings, this)
                .also { app ->
                    app.attachReloadable(reloadable)
                    for (plugin in plugins) app.preinstall(plugin)
                }
                .apply(configure)
                .launch(checkOnly)
        }
    } catch (error: InvalidSetting) {
        val key = error.key.takeIf { it.matches(Regex("[A-Z][A-Z0-9_]*")) } ?: "CONFIG"
        writeEvent("""{"event":"config.invalid","key":"$key"}""")
        exitApplication(2)
    }
}

/** 应用级响应格式配置块，未设置时保持原始 JSON。 */
class ResponseDefaults internal constructor() {
    internal var codec: ResponseCodec = RawResponseCodec

    /** 设置没有在共享契约声明响应格式的过程使用的编解码器。 */
    fun default(codec: ResponseCodec) {
        this.codec = codec
    }
}
