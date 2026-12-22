package io.kotandem.core.resilience

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** 熔断器公开状态：CLOSED 放行全部调用，OPEN 拒绝调用，HALF_OPEN 只放行有限恢复探测。 */
enum class CircuitState { CLOSED, OPEN, HALF_OPEN }

/** 单次调用结果分类：失败累计并可能打开熔断，成功清零失败，忽略不改变任何状态。 */
enum class CircuitOutcome { SUCCESS, FAILURE, IGNORE }

/** 熔断阈值配置，构造时校验范围与正数时限。 */
data class CircuitBreakerConfig(
    val failureThreshold: Int = 5,
    val recoveryTimeout: Duration = 30.seconds,
    val halfOpenRequests: Int = 1,
) {
    init {
        require(failureThreshold > 0) { "Invalid circuit failure threshold" }
        require(recoveryTimeout.isPositive() && recoveryTimeout.isFinite()) { "Invalid circuit recovery timeout" }
        require(halfOpenRequests > 0) { "Invalid circuit half-open requests" }
    }
}

/** 一次状态变化通知，携带熔断器名称与迁移前后的状态。 */
data class CircuitStateChange(val name: String, val from: CircuitState, val to: CircuitState)

/** 熔断状态观察器；在状态提交并释放锁之后同步调用，实现不得阻塞或抛出异常。 */
fun interface CircuitStateObserver {
    /** 接收一次状态变化；实现异常不会回滚已提交的状态。 */
    fun onStateChanged(change: CircuitStateChange)
}

/** 熔断器拒绝调用时抛出；[retryAfter] 为 OPEN 状态下估算的剩余恢复时间，半开试验已满时为 null。 */
class CircuitOpenException(
    val breaker: String,
    val retryAfter: Duration? = null,
) : RuntimeException("Circuit open: $breaker")

/**
 * 按顺序计数失败的熔断器。CLOSED 连续失败达到 [CircuitBreakerConfig.failureThreshold] 后转 OPEN 并开始计时；
 * 经过 [CircuitBreakerConfig.recoveryTimeout] 后的首个调用转 HALF_OPEN。
 * HALF_OPEN 同时最多放行 [CircuitBreakerConfig.halfOpenRequests] 个试验调用：任一成功转 CLOSED，
 * 任一失败重新转 OPEN 并重置计时，忽略结果只归还试验许可、保持半开。
 * 同一状态代次内，先有结论的试验生效；代次变化后才完成的旧调用不改变新状态。
 * 状态读取、许可和结果累计由实例内互斥保护，观察器不在锁内执行；不存在跨实例共享状态。
 */
class CircuitBreaker(
    val name: String,
    val config: CircuitBreakerConfig = CircuitBreakerConfig(),
    private val clock: TimeSource = TimeSource.Monotonic,
    private val observer: CircuitStateObserver = CircuitStateObserver {},
) {
    init {
        require(name.isNotBlank()) { "Invalid circuit breaker name" }
    }

    private val lock = Mutex()
    private var phase = CircuitState.CLOSED
    private var generation = 0L
    private var failures = 0
    private var openedAt: TimeMark? = null
    private var trialsInFlight = 0

    /** 读取最近一次提交的状态；OPEN 到 HALF_OPEN 的迁移在下一个调用尝试许可时发生。 */
    suspend fun state(): CircuitState = lock.withLock { phase }

    /**
     * 在熔断保护下执行 [block]。被打开或半开试验占满的熔断器在进入 [block] 前抛出 [CircuitOpenException]。
     * [block] 抛出非取消异常按 FAILURE 记录并原样抛出；协程取消（CancellationException）按 IGNORE 记录、不计数。
     * 成功返回后由 [classify] 决定结果是 SUCCESS、FAILURE 还是 IGNORE；[classify] 自身抛出异常按 FAILURE 记录。
     * 记录阶段使用 NonCancellable 完成，取消不会遗留未归还的试验许可。
     */
    suspend fun <T> execute(
        classify: (T) -> CircuitOutcome = { CircuitOutcome.SUCCESS },
        block: suspend () -> T,
    ): T {
        val permit = acquirePermit()
        var outcome = CircuitOutcome.IGNORE
        try {
            val value = block()
            outcome = classify(value)
            return value
        } catch (cancel: CancellationException) {
            outcome = CircuitOutcome.IGNORE
            throw cancel
        } catch (error: Throwable) {
            outcome = CircuitOutcome.FAILURE
            throw error
        } finally {
            withContext(NonCancellable) { complete(permit, outcome) }
        }
    }

    private suspend fun acquirePermit(): Permit {
        val changes = mutableListOf<CircuitStateChange>()
        var retryAfter: Duration? = null
        val permit = lock.withLock {
            when (phase) {
                CircuitState.CLOSED -> Permit(generation, trial = false)
                CircuitState.OPEN -> {
                    val opened = openedAt
                    val elapsed = opened?.elapsedNow() ?: Duration.ZERO
                    if (elapsed < config.recoveryTimeout) {
                        retryAfter = config.recoveryTimeout - elapsed
                        null
                    } else {
                        transitionLocked(CircuitState.HALF_OPEN, changes)
                        trialPermitLocked()
                    }
                }
                CircuitState.HALF_OPEN -> trialPermitLocked()
            }
        }
        changes.forEach(::notify)
        return permit ?: throw CircuitOpenException(name, retryAfter)
    }

    private suspend fun complete(permit: Permit, outcome: CircuitOutcome) {
        val changes = mutableListOf<CircuitStateChange>()
        lock.withLock {
            if (permit.completed) return@withLock
            permit.completed = true
            if (permit.generation != generation) return@withLock
            when (phase) {
                CircuitState.CLOSED -> if (!permit.trial) {
                    when (outcome) {
                        CircuitOutcome.SUCCESS -> failures = 0
                        CircuitOutcome.FAILURE -> {
                            failures++
                            if (failures >= config.failureThreshold) transitionLocked(CircuitState.OPEN, changes)
                        }
                        CircuitOutcome.IGNORE -> Unit
                    }
                }
                CircuitState.HALF_OPEN -> if (permit.trial) {
                    trialsInFlight = (trialsInFlight - 1).coerceAtLeast(0)
                    when (outcome) {
                        CircuitOutcome.SUCCESS -> transitionLocked(CircuitState.CLOSED, changes)
                        CircuitOutcome.FAILURE -> transitionLocked(CircuitState.OPEN, changes)
                        CircuitOutcome.IGNORE -> Unit
                    }
                }
                CircuitState.OPEN -> Unit
            }
        }
        changes.forEach(::notify)
    }

    private fun trialPermitLocked(): Permit? {
        if (trialsInFlight >= config.halfOpenRequests) return null
        trialsInFlight++
        return Permit(generation, trial = true)
    }

    private fun transitionLocked(target: CircuitState, changes: MutableList<CircuitStateChange>) {
        if (phase == target) return
        val previous = phase
        phase = target
        generation++
        failures = 0
        trialsInFlight = 0
        openedAt = if (target == CircuitState.OPEN) clock.markNow() else null
        changes += CircuitStateChange(name, previous, target)
    }

    private fun notify(change: CircuitStateChange) {
        try {
            observer.onStateChanged(change)
        } catch (_: Exception) {
            // 指标观察器失败不能改变熔断状态或调用结果。
        }
    }

    /**
     * Project Name: KoTandem
     * Class Name: Permit
     * Description: 一次调用许可，防止重复计数并让旧代次的迟到结果失效。
     */
    private class Permit(val generation: Long, val trial: Boolean) {
        var completed = false
    }
}

/** 按调用方提供的键隔离熔断器状态；同一键共享一个实例，不同键互不影响。 */
class CircuitBreakerRegistry(
    private val config: CircuitBreakerConfig = CircuitBreakerConfig(),
    private val clock: TimeSource = TimeSource.Monotonic,
    private val observer: CircuitStateObserver = CircuitStateObserver {},
) {
    private val lock = Mutex()
    private val breakers = mutableMapOf<String, CircuitBreaker>()

    /** 取得或创建 [key] 的熔断器；键应来自有界的业务维度，不得使用无限增长的原始输入。 */
    suspend fun breaker(key: String): CircuitBreaker {
        require(key.isNotBlank()) { "Invalid circuit breaker key" }
        return lock.withLock { breakers.getOrPut(key) { CircuitBreaker(key, config, clock, observer) } }
    }

    /** 等价于对 [breaker] 调用 [CircuitBreaker.execute]，其余语义相同。 */
    suspend fun <T> execute(
        key: String,
        classify: (T) -> CircuitOutcome = { CircuitOutcome.SUCCESS },
        block: suspend () -> T,
    ): T = breaker(key).execute(classify, block)
}
