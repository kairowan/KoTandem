package io.kotandem.core.health

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** 注册表合成失败报告的原因；不携带异常对象或异常原文。 */
enum class HealthFailure { TIMEOUT, ERROR }

/** 单个检查的评估报告；[failure] 非空表示该结果由注册表在超时或异常后合成。 */
data class HealthCheckReport(
    val name: String,
    val required: Boolean,
    val probes: Set<HealthProbe>,
    val status: HealthStatus,
    val message: String? = null,
    val failure: HealthFailure? = null,
    val dependencies: List<HealthDependency> = emptyList(),
)

/** 一次探针聚合报告；checks 按注册顺序保存本次参与聚合的检查。 */
data class HealthReport(val status: HealthStatus, val checks: List<HealthCheckReport>)

/**
 * 健康检查注册表，为后续 HTTP 的 live/ready/startup/details 端点提供聚合结果，不包含传输实现。
 * 每个探针视图只评估声明了对应 [HealthProbe] 的检查，因此 liveness 默认不包含 readiness 的外部依赖。
 * 聚合优先级：存在强依赖 DOWN 则 DOWN；否则存在可选依赖 DOWN 或任意 DEGRADED 则 DEGRADED；
 * 否则存在 UNKNOWN 则 UNKNOWN；否则 UP（没有参与检查也视为 UP）。
 * 每次调用都并行执行匹配的检查，超时为 DOWN/TIMEOUT，异常为 DOWN/ERROR，二者都不引用异常原文或异常对象。
 * 注册、注销需要串行化，评估使用评估开始时的快照，因此注销不会中断已开始的检查。
 */
class HealthRegistry(private val defaultTimeout: Duration = 5.seconds) {
    init {
        require(defaultTimeout.isPositive() && defaultTimeout.isFinite()) { "Invalid health timeout" }
    }

    private val lock = Mutex()
    private val checks = LinkedHashMap<String, HealthCheck>()

    /** 注册检查；同名默认拒绝，[replace] 为 true 时覆盖并保留原有注册位置。 */
    suspend fun register(check: HealthCheck, replace: Boolean = false) {
        validate(check)
        lock.withLock {
            if (!replace) require(check.name !in checks) { "Duplicate health check: ${check.name}" }
            checks[check.name] = check
        }
    }

    /** 按名称注销检查，返回是否删除了一个检查；已进入评估快照的检查仍会完成。 */
    suspend fun unregister(name: String): Boolean = lock.withLock { checks.remove(name) != null }

    /** 返回当前登记名称的快照，顺序与注册顺序一致。 */
    suspend fun names(): List<String> = lock.withLock { checks.keys.toList() }

    /** liveness 只聚合 LIVENESS 检查，典型是进程内自检，不应包含外部依赖。空注册表为 UP。 */
    suspend fun liveness(): HealthReport = report(HealthProbe.LIVENESS)

    /** readiness 聚合 READINESS 检查；强依赖失败为 DOWN，可选依赖失败为 DEGRADED。 */
    suspend fun readiness(): HealthReport = report(HealthProbe.READINESS)

    /** startup 聚合 STARTUP 检查；全部通过后应用可供流量接入，空注册表立即为 UP。 */
    suspend fun startup(): HealthReport = report(HealthProbe.STARTUP)

    /** 评估全部已注册检查并返回详情；聚合规则与探针报告一致。 */
    suspend fun details(): HealthReport {
        val snapshot = lock.withLock { checks.values.toList() }
        return evaluate(snapshot)
    }

    private suspend fun report(probe: HealthProbe): HealthReport {
        val snapshot = lock.withLock { checks.values.filter { probe in it.probes } }
        return evaluate(snapshot)
    }

    private suspend fun evaluate(selected: List<HealthCheck>): HealthReport {
        val reports = if (selected.isEmpty()) {
            emptyList()
        } else {
            coroutineScope { selected.map { async { evaluate(it) } }.awaitAll() }
        }
        return HealthReport(aggregate(reports), reports)
    }

    private suspend fun evaluate(check: HealthCheck): HealthCheckReport {
        val result = try {
            withTimeout(check.timeout ?: defaultTimeout) { check.check() }
        } catch (timeout: TimeoutCancellationException) {
            if (!currentCoroutineContext().isActive) throw timeout
            return failed(check, HealthFailure.TIMEOUT)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Throwable) {
            // 异常对象和原文不得进入报告；只用固定分类表达失败。
            return failed(check, HealthFailure.ERROR)
        }
        return HealthCheckReport(
            name = check.name,
            required = check.required,
            probes = check.probes,
            status = result.status,
            message = result.message,
            dependencies = result.dependencies,
        )
    }

    private fun failed(check: HealthCheck, failure: HealthFailure) = HealthCheckReport(
        name = check.name,
        required = check.required,
        probes = check.probes,
        status = HealthStatus.DOWN,
        failure = failure,
    )

    private fun validate(check: HealthCheck) {
        require(check.name.matches(NAME_PATTERN)) { "Invalid health check name" }
        require(check.probes.isNotEmpty()) { "Health check must declare at least one probe" }
        val timeout = check.timeout
        require(timeout == null || (timeout.isPositive() && timeout.isFinite())) { "Invalid health check timeout" }
    }

    private companion object {
        val NAME_PATTERN = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,63}")

        fun aggregate(reports: List<HealthCheckReport>): HealthStatus {
            var degraded = false
            var unknown = false
            for (report in reports) {
                when (report.status) {
                    HealthStatus.UP -> Unit
                    HealthStatus.DOWN -> if (report.required) return HealthStatus.DOWN else degraded = true
                    HealthStatus.DEGRADED -> degraded = true
                    HealthStatus.UNKNOWN -> unknown = true
                }
            }
            return when {
                degraded -> HealthStatus.DEGRADED
                unknown -> HealthStatus.UNKNOWN
                else -> HealthStatus.UP
            }
        }
    }
}
