package io.kotandem.core.health

import kotlin.time.Duration

/** 健康状态：UP 正常，DOWN 失败，DEGRADED 可选依赖失败或局部退化，UNKNOWN 尚无法判定。 */
enum class HealthStatus { UP, DOWN, DEGRADED, UNKNOWN }

/** 健康探针视图；liveness 只应包含进程自身存活检查，外部依赖默认只属于 readiness。 */
enum class HealthProbe { LIVENESS, READINESS, STARTUP }

/** 检查报告中的依赖摘要；只保存名称、状态、是否强依赖和非敏感说明，不持有异常。 */
data class HealthDependency(
    val name: String,
    val status: HealthStatus,
    val required: Boolean = true,
    val message: String? = null,
)

/**
 * 单次健康检查结果。message 应为静态、可公开的说明，禁止放入异常原文、凭证或用户数据；
 * dependencies 原样进入详情报告，仅作展示，不参与注册表的聚合判定。
 */
data class HealthResult(
    val status: HealthStatus,
    val message: String? = null,
    val dependencies: List<HealthDependency> = emptyList(),
)

/**
 * 注册到健康注册表的检查。注册表负责应用超时并在超时或抛异常时合成不含异常原文的 DOWN 结果；
 * 实现自身应快速、可取消，并避免在 [check] 中抛出异常作为正常控制流。
 */
interface HealthCheck {
    /** 应用内稳定且唯一的检查名。 */
    val name: String

    /** true 为强依赖，失败让所属探针 DOWN；false 为可选依赖，失败让所属探针 DEGRADED。 */
    val required: Boolean get() = true

    /** 参与的探针视图；默认仅 readiness，因此 liveness 不会隐式依赖外部检查。 */
    val probes: Set<HealthProbe> get() = setOf(HealthProbe.READINESS)

    /** 单次检查超时；null 时应用 [HealthRegistry] 的默认超时。 */
    val timeout: Duration? get() = null

    /** 执行一次检查并返回可公开的状态结果；取消必须向上传播。 */
    suspend fun check(): HealthResult
}

/** 用挂起 lambda 创建健康检查；参数校验在注册时进行，默认参与 readiness 且为强依赖。 */
fun healthCheck(
    name: String,
    required: Boolean = true,
    probes: Set<HealthProbe> = setOf(HealthProbe.READINESS),
    timeout: Duration? = null,
    check: suspend () -> HealthResult,
): HealthCheck {
    val body = check
    return object : HealthCheck {
        override val name: String = name
        override val required: Boolean = required
        override val probes: Set<HealthProbe> = probes
        override val timeout: Duration? = timeout
        override suspend fun check(): HealthResult = body()
    }
}
