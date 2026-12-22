package io.kotandem.core.resilience

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration

/** 舱壁拒绝调用时抛出；[timedOut] 区分队列已满与等待超时，[cause] 仅保留内部超时取消。 */
class BulkheadRejectedException(
    val bulkhead: String,
    val timedOut: Boolean = false,
    cause: Throwable? = null,
) : RuntimeException(
    if (timedOut) "Bulkhead wait timed out: $bulkhead" else "Bulkhead is full: $bulkhead",
    cause,
)

/**
 * 限制同时执行数量的舱壁。默认不排队（[maxWaiting] 为 0），超出并发即拒绝；
 * 可设置有限的等待者数量和 [waitTimeout] 有界等待。许可在正常返回、异常和取消时都归还；
 * 等待者取消会释放排队名额，不占用许可。取消发生前已获得的许可由调用方 finally 归还。
 */
class Bulkhead(
    val name: String,
    private val maxConcurrent: Int,
    private val maxWaiting: Int = 0,
    private val waitTimeout: Duration? = null,
) {
    init {
        require(name.isNotBlank()) { "Invalid bulkhead name" }
        require(maxConcurrent > 0) { "Invalid bulkhead concurrency" }
        require(maxWaiting >= 0) { "Invalid bulkhead waiting count" }
        require(waitTimeout == null || (waitTimeout.isPositive() && waitTimeout.isFinite())) {
            "Invalid bulkhead wait timeout"
        }
    }

    private val permits = Semaphore(maxConcurrent)
    private val lock = Mutex()
    private var waiting = 0

    /** 取得一个许可后执行 [block]，结束或异常时归还；无法在等待策略内取得许可时抛出 [BulkheadRejectedException]。 */
    suspend fun <T> execute(block: suspend () -> T): T {
        acquirePermit()
        try {
            return block()
        } finally {
            permits.release()
        }
    }

    private suspend fun acquirePermit() {
        if (permits.tryAcquire()) return
        if (maxWaiting == 0) throw BulkheadRejectedException(name)
        lock.withLock {
            if (waiting >= maxWaiting) throw BulkheadRejectedException(name)
            waiting++
        }
        var acquired = false
        try {
            val timeout = waitTimeout
            if (timeout == null) permits.acquire() else withTimeout(timeout) { permits.acquire() }
            acquired = true
        } catch (timeout: TimeoutCancellationException) {
            if (!currentCoroutineContext().isActive) throw timeout
            throw BulkheadRejectedException(name, timedOut = true, cause = timeout)
        } finally {
            try {
                withContext(NonCancellable) { lock.withLock { waiting = (waiting - 1).coerceAtLeast(0) } }
            } catch (error: Throwable) {
                if (acquired) permits.release()
                throw error
            }
        }
    }
}

/** 按调用方提供的键隔离舱壁；每个键拥有独立的并发额度与等待队列，首次使用时创建。 */
class BulkheadRegistry(
    private val maxConcurrent: Int,
    private val maxWaiting: Int = 0,
    private val waitTimeout: Duration? = null,
) {
    private val lock = Mutex()
    private val bulkheads = mutableMapOf<String, Bulkhead>()

    /** 取得或创建 [key] 的舱壁；键应来自有界的业务维度，不得使用无限增长的原始输入。 */
    suspend fun bulkhead(key: String): Bulkhead {
        require(key.isNotBlank()) { "Invalid bulkhead key" }
        return lock.withLock {
            bulkheads.getOrPut(key) { Bulkhead(key, maxConcurrent, maxWaiting, waitTimeout) }
        }
    }

    /** 等价于对 [bulkhead] 调用 [Bulkhead.execute]。 */
    suspend fun <T> execute(key: String, block: suspend () -> T): T = bulkhead(key).execute(block)
}
