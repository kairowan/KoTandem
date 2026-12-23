package io.kotandem.config.source

import io.kotandem.core.config.Configuration
import io.kotandem.core.config.InvalidSetting
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 一次成功读取的不可变配置快照；revision 从 1 起随有效变化递增，旧快照始终保持原样。 */
class ConfigurationSnapshot internal constructor(
    val revision: Long,
    /** 按该版本已解析值重建的配置对象，不再读取之后变化的外部环境。 */
    val configuration: Configuration,
    values: Map<String, String>,
) {
    /** 已解析的白名单字段值，键是不带 KOTANDEM_ 前缀的设置名；可能含凭证，禁止整体记录或回显。 */
    val values: Map<String, String> = values.toMap()

    /** 快照的环境名，直接取自 [configuration]，不通过覆盖文件改变。 */
    val environment: String get() = configuration.environment

    init {
        require(revision >= 1) { "Invalid configuration revision" }
    }

    internal fun hasSameSettings(other: ConfigurationSnapshot): Boolean =
        environment == other.environment && values == other.values
}

/** 一次重新读取的结果；只携带 revision、快照或白名单字段编码，不携带原始配置与异常文本。 */
sealed interface ConfigurationReloadResult {
    /** 结果对应的当前快照版本。 */
    val revision: Long

    /**
     * Project Name: KoTandem
     * Class Name: Updated
     * Description: 重新读取得到不同的有效配置，旧快照已被新版本替换并已通知订阅者。
     */
    data class Updated(val snapshot: ConfigurationSnapshot) : ConfigurationReloadResult {
        override val revision: Long get() = snapshot.revision
    }

    /**
     * Project Name: KoTandem
     * Class Name: Unchanged
     * Description: 重新读取成功且环境与白名单字段值均未变化，revision 不变且不通知订阅者。
     */
    data class Unchanged(override val revision: Long) : ConfigurationReloadResult

    /**
     * Project Name: KoTandem
     * Class Name: Failed
     * Description: 重新读取或校验失败，保留原快照与 revision，只暴露安全的配置字段编码。
     */
    data class Failed(override val revision: Long, val key: String) : ConfigurationReloadResult
}

/**
 * 持有可手动重新读取的配置快照，供服务器在受控时机刷新配置。
 *
 * 初次加载与 [tryReload] 复用 [loadConfiguration] 的文件分层、字段白名单、环境覆盖与占位符规则，
 * 并额外解析全部白名单字段、调用 [validate] 预检。快照的 Configuration 冻结为该版本的解析值与 ENV，
 * 之后环境改变必须再次 reload；未列入 fields 的环境变量键不会进入快照。任何一步失败都保留旧快照，不递增 revision，
 * 不发送通知，也不把文件原文、凭证或异常消息放进结果。
 * 默认不启动后台协程；显式调用 [startPolling] 可按间隔重载，Flow 订阅本身不会触发读取。
 * 配置更新只更换快照，不重建已启动的连接、线程池、监听器或服务；需要新设置的资源必须由应用在明确
 * 边界重建。较旧快照及其派生的设置对象也不得被生命周期更长的资源继续持有。
 */
class ReloadableConfiguration private constructor(
    private val fields: Map<String, String>,
    private val environment: (String) -> String?,
    private val path: String?,
    private val defaultPath: String,
    private val read: (String) -> String?,
    private val validate: (Configuration) -> Unit,
    initial: ConfigurationSnapshot,
    initialFilePresent: Boolean,
) {
    private val reloadLock = Mutex()
    private val current = MutableStateFlow(initial)
    private var baseFilePresent = initialFilePresent
    private val updates = MutableSharedFlow<ConfigurationSnapshot>(
        replay = 0,
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** 当前生效的完整快照；读取不会挂起，并始终指向某个不可变版本。 */
    val snapshot: ConfigurationSnapshot get() = current.value

    /**
     * 成功变化的快照通知。热流且不重放，只在产生新 revision 时发出。
     * 订阅者较慢或没有订阅者时通知可能被合并为最新一次，始终以 [snapshot] 为准。
     * 取消收集只停止接收通知，不影响 reload；重载串行执行，重复、无效或失败的重载不发送通知。
     */
    val changes: Flow<ConfigurationSnapshot> = updates.asSharedFlow()

    /**
     * 重新读取并校验配置，返回结构化结果；除取消外不抛出配置错误。
     * 并发调用由互斥锁串行化；只有本次读取的有效字段值或环境与当前快照不同才递增 revision 并通知，
     * 失败时返回 [ConfigurationReloadResult.Failed] 且保留旧快照。
     *
     * [apply] 在候选配置通过验证后、当前快照提交前执行，用于动态更新或资源重建。它可抛
     * [InvalidSetting] 报告安全的配置字段，或抛其他异常表示应用失败；两种失败都保留旧快照且不发送更新通知。
     * 回调必须保证自身失败时旧资源仍可使用，且不得再次调用重载（会与当前互斥锁死锁）。
     */
    suspend fun tryReload(apply: suspend (ConfigurationSnapshot) -> Unit = {}): ConfigurationReloadResult = reloadLock.withLock {
        val previous = current.value
        val (loaded, filePresent) = try {
            loadSnapshot(previous.revision + 1, fields, environment, path, defaultPath, read, validate)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: InvalidSetting) {
            return@withLock ConfigurationReloadResult.Failed(previous.revision, safeConfigurationKey(error.key))
        } catch (_: Exception) {
            return@withLock ConfigurationReloadResult.Failed(previous.revision, CONFIGURATION_ERROR_KEY)
        }
        if (baseFilePresent && !filePresent) {
            return@withLock ConfigurationReloadResult.Failed(previous.revision, "CONFIG_FILE")
        }
        if (loaded.hasSameSettings(previous)) {
            baseFilePresent = filePresent
            return@withLock ConfigurationReloadResult.Unchanged(previous.revision)
        }
        try {
            apply(loaded)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: InvalidSetting) {
            return@withLock ConfigurationReloadResult.Failed(previous.revision, safeConfigurationKey(error.key))
        } catch (_: Exception) {
            return@withLock ConfigurationReloadResult.Failed(previous.revision, CONFIG_APPLY_KEY)
        }
        baseFilePresent = filePresent
        current.value = loaded
        updates.tryEmit(loaded)
        ConfigurationReloadResult.Updated(loaded)
    }

    /**
     * 重新读取配置；变化时返回新快照，无变化时返回当前快照。
     * 失败时抛出只含安全字段编码的 [InvalidSetting] 并保留旧快照；需要检查失败原因时使用 [tryReload]。
     */
    suspend fun reload(): ConfigurationSnapshot = when (val result = tryReload()) {
        is ConfigurationReloadResult.Updated -> result.snapshot
        is ConfigurationReloadResult.Unchanged -> snapshot
        is ConfigurationReloadResult.Failed -> throw InvalidSetting(result.key)
    }

    /**
     * 在 [scope] 中按 [intervalMillis] 串行轮询并调用 [tryReload]；返回的 [Job] 由调用方取消。
     *
     * 首次轮询发生在等待一个间隔之后；加载、校验或应用失败只保留旧快照，下一轮继续尝试。
     * 连续相同的失败只调用一次 [onFailure]，成功后重置。回调抛出异常会终止轮询。
     * 不并发执行两次重载，重载与回调耗时从下一次等待开始计算。取消传播并停止后续轮询。
     */
    fun startPolling(
        scope: CoroutineScope,
        intervalMillis: Long,
        onFailure: (ConfigurationReloadResult.Failed) -> Unit = {},
        apply: suspend (ConfigurationSnapshot) -> Unit = {},
    ): Job {
        require(intervalMillis in 1..3_600_000) { "Invalid configuration polling interval" }
        return scope.launch {
            var previousFailure: ConfigurationReloadResult.Failed? = null
            while (isActive) {
                delay(intervalMillis)
                val failure = tryReload(apply) as? ConfigurationReloadResult.Failed
                if (failure != null && failure != previousFailure) {
                    val key = failure.key
                    onFailure(if (key in fields.values || key in pollingErrorKeys) failure else failure.copy(key = "CONFIG"))
                }
                previousFailure = failure
            }
        }
    }

    companion object {
        /**
         * 按 [loadConfiguration] 的相同规则完成初次加载，初始 revision 为 1。
         *
         * [fields] 是文件字段白名单，[environment] 在每次读取时重新求值以支持环境切换；[path] 显式指定的
         * 文件必须存在，未指定时默认文件可以缺省并回落默认值；曾成功读取的基础文件之后消失则按 CONFIG_FILE
         * 失败，不会当成空配置。[read] 可在测试或嵌入场景注入读取器，
         * 但返回文本仍受单文件大小上限约束。[validate] 接收按现有规则构造的 [Configuration]，用于运行现有
         * 设置类预检（例如 [ServerSettings]），抛出的 [InvalidSetting] 只保留字段编码。所有白名单字段的
         * 占位符都会预先解析，因此未启用功能中缺失的环境占位符同样会让本次加载失败。
         * 初始加载失败时抛出 [InvalidSetting]，不创建对象。
         */
        fun load(
            fields: Map<String, String>,
            environment: (String) -> String?,
            path: String? = null,
            defaultPath: String = "config/application.yaml",
            read: (String) -> String? = ::readConfigurationFile,
            validate: (Configuration) -> Unit = {},
        ): ReloadableConfiguration {
            val allowedFields = fields.toMap()
            val (initial, filePresent) =
                loadSnapshot(1, allowedFields, environment, path, defaultPath, read, validate)
            return ReloadableConfiguration(
                allowedFields, environment, path, defaultPath, read, validate, initial, filePresent,
            )
        }
    }
}

private const val CONFIGURATION_ERROR_KEY = "CONFIG"
private const val CONFIG_APPLY_KEY = "CONFIG_APPLY"
private val pollingErrorKeys = setOf(
    "CONFIG", "CONFIG_APPLY", "CONFIG_RESTART_REQUIRED", "CONFIG_FILE", "CONFIG_FORMAT",
    "CONFIG_ROOT", "CONFIG_SIZE", "CONFIG_KEY", "ENV",
)
private val configurationKeyPattern = Regex("[A-Z][A-Z0-9_]*")

private fun safeConfigurationKey(key: String): String =
    key.takeIf { it.length in 1..64 && configurationKeyPattern.matches(it) } ?: CONFIGURATION_ERROR_KEY

private fun loadSnapshot(
    revision: Long,
    fields: Map<String, String>,
    environment: (String) -> String?,
    path: String?,
    defaultPath: String,
    read: (String) -> String?,
    validate: (Configuration) -> Unit,
): Pair<ConfigurationSnapshot, Boolean> {
    val basePath = path ?: defaultPath
    var baseFilePresent = false
    try {
        val boundedRead: (String) -> String? = { name ->
            val content = read(name)
            if (name == basePath) baseFilePresent = content != null
            if (content != null && content.encodeToByteArray().size > MAX_CONFIGURATION_BYTES) {
                throw InvalidSetting("CONFIG_SIZE")
            }
            content
        }
        val loaded = loadConfiguration(fields, environment, path, defaultPath, boundedRead)
        val values = LinkedHashMap<String, String>()
        for (key in fields.values.distinct()) {
            val value = loaded[key] ?: continue
            values[key] = value
        }
        val configuration = frozenConfiguration(values, loaded.environment)
        validate(configuration)
        return ConfigurationSnapshot(revision, configuration, values) to baseFilePresent
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: InvalidSetting) {
        val key = safeConfigurationKey(error.key)
        if (key == error.key) throw error
        throw InvalidSetting(key)
    } catch (_: Exception) {
        throw InvalidSetting(CONFIGURATION_ERROR_KEY)
    }
}

/**
 * 用已经解析的白名单值重建 Configuration，使其不随环境变量原函数之后的变化而改变。
 * 只覆盖白名单字段与 ENV；不在 fields 中的环境变量键不会出现在快照里。
 */
private fun frozenConfiguration(values: Map<String, String>, environment: String): Configuration {
    val scopedPrefix = "${environment.uppercase()}_"
    val resolved = LinkedHashMap<String, String>(values).apply { put("ENV", environment) }
    return Configuration { name ->
        if (name == "KOTANDEM_ENV") {
            environment
        } else if (name.startsWith("KOTANDEM_")) {
            val bare = name.removePrefix("KOTANDEM_")
            resolved[bare] ?: resolved[bare.removePrefix(scopedPrefix)]
        } else {
            null
        }
    }
}
