package io.kotandem.scheduler.job

import kotlinx.serialization.Serializable

/**
 * Project Name: KoTandem
 * Class Name: JobPolicy
 * Description: 描述单个 Job 的超时、并发、重试退避与抖动上限，默认只执行一次且不允许同一 Job 重叠。
 *
 * 超时与退避使用带协作取消的挂起等待，不响应取消的同步阻塞 work 不会被强制中止。
 * [jitterMillis] 只叠加在固定延迟／固定间隔的重复等待和重试等待上，不改变首次触发的初始延迟，
 * 也不移动 Cron 的日历时刻。
 */
@Serializable
data class JobPolicy(
    /** 单次尝试的执行时限，null 表示不设时限。 */
    val timeoutMillis: Long? = null,
    /** 同一 Job 同时运行（含重试退避）的次数上限，1 表示禁止重叠。 */
    val maxConcurrency: Int = 1,
    /** 首次失败之后允许的额外尝试次数，0 表示不重试。 */
    val maxRetries: Int = 0,
    /** 第一次重试前的等待时间。 */
    val retryDelayMillis: Long = 0,
    /** 每次重试等待的倍增系数，1.0 表示固定重试间隔。 */
    val retryBackoffFactor: Double = 2.0,
    /** 重试等待上限，null 表示不额外封顶；抖动仍在此之后叠加。 */
    val maxRetryDelayMillis: Long? = null,
    /** 每次重试等待与重复触发间隔额外叠加的 [0, jitterMillis] 随机毫秒数。 */
    val jitterMillis: Long = 0,
) {
    init {
        require(timeoutMillis == null || timeoutMillis > 0) { "Invalid timeoutMillis" }
        require(maxConcurrency >= 1) { "Invalid maxConcurrency" }
        require(maxRetries >= 0) { "Invalid maxRetries" }
        require(retryDelayMillis >= 0) { "Invalid retryDelayMillis" }
        require(retryBackoffFactor >= 1.0 && retryBackoffFactor.isFinite()) { "Invalid retryBackoffFactor" }
        require(maxRetryDelayMillis == null || maxRetryDelayMillis > 0) { "Invalid maxRetryDelayMillis" }
        require(jitterMillis >= 0) { "Invalid jitterMillis" }
    }
}
