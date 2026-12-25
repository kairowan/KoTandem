package io.kotandem.server.application

import io.kotandem.contract.codec.RpcMethodPolicy
import io.kotandem.contract.codec.procedure
import io.kotandem.contract.route.HttpMethod
import io.kotandem.contract.route.httpRoute
import io.kotandem.core.config.InvalidSetting
import io.kotandem.core.lifecycle.ModuleKey
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable

/** 单个健康探针的检查结果，状态详情保持简短且不含敏感凭据。 */
data class HealthCheckResult(
    val healthy: Boolean,
    val detail: String = if (healthy) "ok" else "unhealthy",
)

/** 健康检查端点的公开 JSON 响应体。 */
@Serializable
data class HealthReport(
    val status: String,
    val checks: Map<String, String> = emptyMap(),
)

/** 健康检查 GET 路由的空请求载体。 */
@Serializable
internal class HealthProbeRequest

/** 应用内共享的健康检查注册表；各外部集成插件与业务模块可登记自己的就绪探针。 */
class HealthRegistry {
    private val mutex = Mutex()
    private val probes = linkedMapOf<String, suspend () -> HealthCheckResult>()

    /** 登记或更新一个具名探针；探针在每次健康检查时执行并隔离单点异常。 */
    suspend fun register(name: String, probe: suspend () -> HealthCheckResult) {
        require(name.isNotBlank() && name.none { it.isWhitespace() || it.isISOControl() }) {
            "Invalid health probe name"
        }
        mutex.withLock { probes[name] = probe }
    }

    /** 运行全部已登记探针并汇总整体状态（全部通过为 `ok`，任一失败为 `degraded`）。 */
    suspend fun evaluate(includeChecks: Boolean = true): HealthReport {
        val snapshot = mutex.withLock { probes.entries.map { it.key to it.value } }
        val results = linkedMapOf<String, String>()
        var allHealthy = true
        for ((name, probe) in snapshot) {
            val outcome = try {
                probe()
            } catch (_: Exception) {
                HealthCheckResult(healthy = false, detail = "error")
            }
            if (!outcome.healthy) allHealthy = false
            if (includeChecks) results[name] = outcome.detail
        }
        return HealthReport(
            status = if (allHealthy) "ok" else "degraded",
            checks = results,
        )
    }
}

/** 健康检查插件的可选配置项。 */
class HealthPluginConfig {
    /** 暴露的 HTTP GET 路径，默认 `/healthz`（避开框架保留路径 `/health`），须以 `/` 开头且不含查询串或空白。 */
    var path: String = "/healthz"

    /** 是否在响应体中返回各个子探针的摘要状态。 */
    var includeChecks: Boolean = true
}

/** 健康检查注册表在 DI 容器中的稳定键，供其他插件登记探针。 */
val HealthRegistryKey: ModuleKey<HealthRegistry> = ModuleKey("kotandem.health.registry")

/** 内置零依赖健康检查插件：注册 [HealthRegistryKey] 并自动挂载匿名 `GET /healthz` 路由。 */
val HealthPlugin: ApplicationPlugin<HealthPluginConfig> = createApplicationPlugin(
    id = "kotandem.health",
    createConfig = ::HealthPluginConfig,
) {
    validate { _, cfg ->
        val path = cfg.path
        val reserved = path == "/health" || path.startsWith("/health/") || path == "/ready" || path == "/metrics" ||
            path == "/rpc" || path.startsWith("/rpc/") || path == "/events" || path.startsWith("/events/") ||
            path == "/sync" || path.startsWith("/sync/")
        val valid = path.startsWith("/") &&
            !reserved &&
            !path.contains('?') &&
            !path.contains('#') &&
            path.none { it.isWhitespace() || it.isISOControl() }
        if (!valid) throw InvalidSetting("HEALTH_PATH")
    }
    modules {
        provide(HealthRegistryKey) { HealthRegistry() }
    }
    val routePath = config.path
    val includeChecks = config.includeChecks
    routes { services ->
        val healthProcedure = procedure<HealthProbeRequest, HealthReport>(
            name = "kotandem.health.check",
            policy = RpcMethodPolicy(readOnly = true, anonymous = true),
            route = httpRoute(HttpMethod.GET, routePath),
        )
        bindPublic(healthProcedure) {
            services[HealthRegistryKey].evaluate(includeChecks = includeChecks)
        }
    }
}
