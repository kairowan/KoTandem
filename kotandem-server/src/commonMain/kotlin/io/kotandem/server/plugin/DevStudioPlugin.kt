package io.kotandem.server.plugin

import io.kotandem.contract.codec.RpcMethodPolicy
import io.kotandem.contract.codec.procedure
import io.kotandem.contract.route.HttpMethod
import io.kotandem.contract.route.httpRoute
import io.kotandem.contract.version.FeatureFlagSnapshot
import io.kotandem.core.config.InvalidSetting
import io.kotandem.core.lifecycle.ModuleKey
import io.kotandem.server.application.ApplicationPlugin
import io.kotandem.server.application.HealthRegistryKey
import io.kotandem.server.application.HealthReport
import io.kotandem.server.application.LiveSyncHubKey
import io.kotandem.server.application.createApplicationPlugin
import kotlinx.serialization.Serializable

/** 开发台快照中展示的脱敏审计条目摘要。 */
@Serializable
data class DevAuditSummary(
    val action: String,
    val result: String,
    val targetType: String? = null,
)

/** 开发台 `GET /_dev/snapshot` 返回的全栈运行态聚合视图。 */
@Serializable
data class DevStudioSnapshot(
    val environment: String,
    val host: String,
    val port: Int,
    val health: HealthReport? = null,
    val liveTopics: List<String> = emptyList(),
    val flags: FeatureFlagSnapshot? = null,
    val minimumAppVersion: String? = null,
    val latestAppVersion: String? = null,
    val recentCalls: List<RecordedCall> = emptyList(),
    val recentAudits: List<DevAuditSummary> = emptyList(),
)

/** 开发台快照端点的空请求载体。 */
@Serializable
internal class DevStudioRequest

/** 开发态嵌入式控制台插件配置项；默认严格禁止在 `production` 环境启用。 */
class DevStudioConfig {
    /** 暴露运行态聚合快照的 HTTP GET 路径。 */
    var path: String = "/_dev/snapshot"

    /** 是否聚合 [HealthRegistryKey] 健康探针（需同时安装 `HealthPlugin`）。 */
    var includeHealth: Boolean = false

    /** 是否聚合 [LiveSyncHubKey] 活跃主题列表（需同时安装 `LiveSyncPlugin`）。 */
    var includeLiveSync: Boolean = false

    /** 是否聚合 [FeatureFlagsKey] 当前开关快照（需同时安装 `TandemFlagsPlugin`）。 */
    var includeFlags: Boolean = false

    /** 是否聚合 [AppVersionGateKey] 当前版本门禁（需同时安装 `AppVersionGatePlugin`）。 */
    var includeAppVersion: Boolean = false

    /** 是否聚合 [TrafficRecorderKey] 最近调用记录（需同时安装 `TrafficRecorderPlugin`）。 */
    var includeTraffic: Boolean = false

    /** 可选内存审计出口引用，用于在开发台展示最近审计记录。 */
    var auditSink: InMemoryAuditSink? = null
}

/** 开发台配置快照在 DI 容器中的稳定键。 */
val DevStudioConfigKey: ModuleKey<DevStudioConfig> = ModuleKey("kotandem.dev.studio.config")

/**
 * 开发态嵌入式控制台插件：在 `development` / `test` 环境挂载 `GET /_dev/snapshot`，
 * 将健康探针、实时同步主题、功能开关、版本门禁、近期流量录制与审计事件聚合成一份结构化视图；
 * 生产环境（`production`）在离线预检阶段即强制拒绝，确保零生产暴露风险。
 */
val DevStudioPlugin: ApplicationPlugin<DevStudioConfig> = createApplicationPlugin(
    id = "kotandem.dev.studio",
    createConfig = ::DevStudioConfig,
) {
    validate { cfg, pluginCfg ->
        if (cfg.environment == "production") throw InvalidSetting("DEV_STUDIO_ENV")
        val path = pluginCfg.path
        val reserved = path == "/health" || path.startsWith("/health/") || path == "/ready" || path == "/metrics" ||
            path == "/rpc" || path.startsWith("/rpc/") || path == "/events" || path.startsWith("/events/") ||
            path == "/sync" || path.startsWith("/sync/")
        if (!path.startsWith("/") || reserved || path.any { it.isWhitespace() || it.isISOControl() }) {
            throw InvalidSetting("DEV_STUDIO_PATH")
        }
    }
    val capturedCfg = config
    val capturedEnv = configuration.environment
    val capturedHost = server.host
    val capturedPort = server.port
    modules {
        provide(DevStudioConfigKey) { capturedCfg }
    }
    routes { services ->
        val endpoint = procedure<DevStudioRequest, DevStudioSnapshot>(
            name = "kotandem.dev.studio.snapshot",
            policy = RpcMethodPolicy(readOnly = true, anonymous = true),
            route = httpRoute(HttpMethod.GET, capturedCfg.path),
        )
        bindPublic(endpoint) {
            val health = if (capturedCfg.includeHealth) services[HealthRegistryKey].evaluate() else null
            val liveTopics = if (capturedCfg.includeLiveSync) services[LiveSyncHubKey].topicNames().sorted() else emptyList()
            val flags = if (capturedCfg.includeFlags) services[FeatureFlagsKey].snapshot.value else null
            val versions = if (capturedCfg.includeAppVersion) services[AppVersionGateKey].versions.value else null
            val calls = if (capturedCfg.includeTraffic) services[TrafficRecorderKey].snapshot() else emptyList()
            val audits = capturedCfg.auditSink?.snapshot()?.map { event ->
                DevAuditSummary(
                    action = event.action,
                    result = event.result.name.lowercase(),
                    targetType = event.targetType,
                )
            }.orEmpty()
            DevStudioSnapshot(
                environment = capturedEnv,
                host = capturedHost,
                port = capturedPort,
                health = health,
                liveTopics = liveTopics,
                flags = flags,
                minimumAppVersion = versions?.first?.toString(),
                latestAppVersion = versions?.second?.toString(),
                recentCalls = calls,
                recentAudits = audits,
            )
        }
    }
}
