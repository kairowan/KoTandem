package io.kotandem.server.plugin

import io.kotandem.contract.error.BusinessException
import io.kotandem.contract.version.AppVersionStatus
import io.kotandem.contract.version.AppVersionTandemSpec
import io.kotandem.contract.version.FeatureFlagSnapshot
import io.kotandem.contract.version.SemanticVersion
import io.kotandem.contract.version.TandemFlagsSpec
import io.kotandem.contract.version.UpgradeRequiredError
import io.kotandem.contract.version.appVersionCheckProcedure
import io.kotandem.contract.version.featureFlagsFetchProcedure
import io.kotandem.core.config.Configuration
import io.kotandem.core.config.InvalidSetting
import io.kotandem.core.lifecycle.ModuleKey
import io.kotandem.server.application.ApplicationPlugin
import io.kotandem.server.application.LiveSyncHubKey
import io.kotandem.server.application.createApplicationPlugin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 服务端版本门禁配置项，支持通过 YAML 配置热重载动态拉高最低支持版本。 */
class AppVersionGateConfig {
    /** 最低允许版本（低于此值触发 `upgrade_required`）。 */
    var minimumVersion: String = "1.0.0"

    /** 最新推荐版本（低于此值返回 `updateRecommended = true`）。 */
    var latestVersion: String = "1.0.0"

    /** 是否自动挂载 `GET /tandem/version` 公开探测端点。 */
    var exposeEndpoint: Boolean = true
}

/** 持有当前生效版本阈值的线程安全门禁服务，支持配置热重载实时更新而不重启进程。 */
class AppVersionGate(
    initialMinimum: SemanticVersion,
    initialLatest: SemanticVersion,
) {
    private val state = MutableStateFlow(initialMinimum to initialLatest)

    /** 实时只读版本阈值流（`minimum to latest`）。 */
    val versions: StateFlow<Pair<SemanticVersion, SemanticVersion>> = state.asStateFlow()

    /** 热更新最低版本与推荐版本，要求 `latest >= minimum`。 */
    fun update(minimum: SemanticVersion, latest: SemanticVersion) {
        require(latest >= minimum) { "latestVersion must not be lower than minimumVersion" }
        state.value = minimum to latest
    }

    /** 评估客户端版本号并返回结构化升级状态。 */
    fun evaluate(clientVersion: String): AppVersionStatus {
        val current = SemanticVersion.parse(clientVersion)
        val (minimum, latest) = state.value
        return AppVersionStatus(
            minimumVersion = minimum.toString(),
            latestVersion = latest.toString(),
            upgradeRequired = current < minimum,
            updateRecommended = current < latest,
        )
    }

    /** 强校验客户端版本，低于最低支持版本时立即抛出 [UpgradeRequiredError]（HTTP 426）。 */
    fun requireSupported(clientVersion: String) {
        if (evaluate(clientVersion).upgradeRequired) {
            throw BusinessException(UpgradeRequiredError)
        }
    }
}

/** [AppVersionGate] 在 DI 容器中的稳定键。 */
val AppVersionGateKey: ModuleKey<AppVersionGate> = ModuleKey("kotandem.app.version.gate")

/**
 * 与客户端 `AppVersionClientPlugin` 成对使用的服务端版本门禁插件：
 * 支持 `appVersion.minimum` / `appVersion.latest` 严格配置白名单、离线预检与 `onConfigurationReload` 不重启热调版本线。
 */
val AppVersionGatePlugin: ApplicationPlugin<AppVersionGateConfig> = createApplicationPlugin(
    id = AppVersionTandemSpec.id,
    createConfig = ::AppVersionGateConfig,
    apiVersion = AppVersionTandemSpec.apiVersion,
    configFields = mapOf(
        "appVersion.minimum" to "APP_MIN_VERSION",
        "appVersion.latest" to "APP_LATEST_VERSION",
    ),
) {
    fun resolveVersions(cfg: Configuration, pluginCfg: AppVersionGateConfig): Pair<SemanticVersion, SemanticVersion> {
        val minRaw = cfg["APP_MIN_VERSION"]?.takeIf { it.isNotBlank() } ?: pluginCfg.minimumVersion
        val latestRaw = cfg["APP_LATEST_VERSION"]?.takeIf { it.isNotBlank() } ?: pluginCfg.latestVersion
        val minimum = SemanticVersion.parseOrNull(minRaw) ?: throw InvalidSetting("APP_MIN_VERSION")
        val latest = SemanticVersion.parseOrNull(latestRaw) ?: throw InvalidSetting("APP_LATEST_VERSION")
        if (latest < minimum) throw InvalidSetting("APP_LATEST_VERSION")
        return minimum to latest
    }

    validate { cfg, pluginCfg -> resolveVersions(cfg, pluginCfg) }

    val capturedCfg = config
    val capturedConfiguration = configuration
    var gateRef: AppVersionGate? = null
    modules {
        provide(AppVersionGateKey) {
            val (minimum, latest) = resolveVersions(capturedConfiguration, capturedCfg)
            AppVersionGate(minimum, latest).also { gateRef = it }
        }
    }
    if (capturedCfg.exposeEndpoint) {
        routes { services ->
            bindPublic(appVersionCheckProcedure) { request ->
                services[AppVersionGateKey].evaluate(request.version)
            }
        }
    }
    onConfigurationReload { snapshot ->
        val (minimum, latest) = resolveVersions(snapshot.configuration, capturedCfg)
        gateRef?.update(minimum, latest)
    }
}

/** 端云实时功能开关插件配置项，可联动 `LiveSyncPlugin` 向在线端实时推送开关更新。 */
class TandemFlagsConfig {
    /** 初始布尔功能开关表。 */
    val initialFlags: MutableMap<String, Boolean> = linkedMapOf()

    /** 初始灰度变体字符串表。 */
    val initialVariants: MutableMap<String, String> = linkedMapOf()

    /** 是否自动挂载 `GET /tandem/flags` 拉取端点。 */
    var exposeEndpoint: Boolean = true

    /** 为 true 且已安装 `LiveSyncPlugin` 时，每次开关更新自动向 [liveTopic] 推送最新快照。 */
    var publishToLiveSync: Boolean = false

    /** 联动 `LiveSyncPlugin` 推送开关快照的主题名。 */
    var liveTopic: String = "kotandem.flags"
}

/** 托管应用功能开关快照的内存存储，每次更新单调递增修订号并可选广播到实时主题。 */
class FeatureFlagsStore(
    initialFlags: Map<String, Boolean> = emptyMap(),
    initialVariants: Map<String, String> = emptyMap(),
    private val onUpdate: (suspend (FeatureFlagSnapshot) -> Unit)? = null,
) {
    private val mutex = Mutex()
    private val state = MutableStateFlow(
        FeatureFlagSnapshot(
            revision = 1L,
            flags = initialFlags.toMap(),
            variants = initialVariants.toMap(),
        ),
    )

    /** 只读功能开关快照流。 */
    val snapshot: StateFlow<FeatureFlagSnapshot> = state.asStateFlow()

    /** 读取当前快照中的布尔开关。 */
    fun isEnabled(name: String, defaultValue: Boolean = false): Boolean =
        state.value.isEnabled(name, defaultValue)

    /** 读取当前快照中的灰度变体。 */
    fun variant(name: String, defaultValue: String = ""): String =
        state.value.variant(name, defaultValue)

    /** 原子更新单个布尔开关并推进修订号，随后触发实时推送回调。 */
    suspend fun setFlag(name: String, enabled: Boolean): FeatureFlagSnapshot {
        require(name.isNotBlank() && name.none { it.isWhitespace() || it.isISOControl() }) { "Invalid flag name" }
        val updated = mutex.withLock {
            val current = state.value
            val next = current.copy(
                revision = current.revision + 1L,
                flags = current.flags + (name to enabled),
            )
            state.value = next
            next
        }
        onUpdate?.invoke(updated)
        return updated
    }

    /** 原子更新单个灰度变体并推进修订号，随后触发实时推送回调。 */
    suspend fun setVariant(name: String, value: String): FeatureFlagSnapshot {
        require(name.isNotBlank() && name.none { it.isWhitespace() || it.isISOControl() }) { "Invalid variant name" }
        val updated = mutex.withLock {
            val current = state.value
            val next = current.copy(
                revision = current.revision + 1L,
                variants = current.variants + (name to value),
            )
            state.value = next
            next
        }
        onUpdate?.invoke(updated)
        return updated
    }
}

/** [FeatureFlagsStore] 在 DI 容器中的稳定键。 */
val FeatureFlagsKey: ModuleKey<FeatureFlagsStore> = ModuleKey("kotandem.flags.store")

/** 官方端云功能开关插件：提供 [FeatureFlagsKey]、`GET /tandem/flags` 端点及可选 `LiveSyncPlugin` 实时推送联动。 */
val TandemFlagsPlugin: ApplicationPlugin<TandemFlagsConfig> = createApplicationPlugin(
    id = TandemFlagsSpec.id,
    createConfig = ::TandemFlagsConfig,
    apiVersion = TandemFlagsSpec.apiVersion,
) {
    validate { _, cfg ->
        if (cfg.liveTopic.isBlank() || cfg.liveTopic.any { it.isWhitespace() || it.isISOControl() }) {
            throw InvalidSetting("FLAGS_LIVE_TOPIC")
        }
    }
    val capturedCfg = config
    modules {
        val deps = if (capturedCfg.publishToLiveSync) arrayOf<ModuleKey<*>>(LiveSyncHubKey) else emptyArray()
        provide(FeatureFlagsKey, *deps) {
            val liveTopic = if (capturedCfg.publishToLiveSync) {
                this[LiveSyncHubKey].topic<FeatureFlagSnapshot>(capturedCfg.liveTopic)
            } else {
                null
            }
            val store = FeatureFlagsStore(
                initialFlags = capturedCfg.initialFlags,
                initialVariants = capturedCfg.initialVariants,
                onUpdate = liveTopic?.let { topic -> { snap -> topic.publish(snap) } },
            )
            liveTopic?.publish(store.snapshot.value)
            store
        }
    }
    if (capturedCfg.exposeEndpoint) {
        routes { services ->
            bindPublic(featureFlagsFetchProcedure) {
                services[FeatureFlagsKey].snapshot.value
            }
        }
    }
}
