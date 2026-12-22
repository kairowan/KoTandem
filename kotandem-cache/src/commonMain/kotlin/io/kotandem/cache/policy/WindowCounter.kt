package io.kotandem.cache.policy

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.TimeSource

/** 固定窗口以首次成功占用额度为起点，受限请求不延长窗口。 */
data class WindowPolicy(val seconds: Int, val total: Int, val perSubject: Int) {
    init {
        require(seconds > 0 && total > 0 && perSubject in 1..total)
    }
}

/** 每个实例绑定一个业务窗口。原子检查并同时扣减全局与单主体额度。 */
fun interface WindowCounter {
    /** 返回 false 表示额度已耗尽。存储失败由调用方按业务风险处理，不自动重试。 */
    suspend fun acquire(subject: String, policy: WindowPolicy): Boolean
}

/** 进程内固定窗口，使用单调时钟，不持有超过全局额度的主体记录。 */
class LocalWindow(private val clock: TimeSource = TimeSource.Monotonic) : WindowCounter {
    private val lock = Mutex()
    private var start = clock.markNow()
    private var requests = 0
    private val attempts = mutableMapOf<String, Int>()

    override suspend fun acquire(subject: String, policy: WindowPolicy): Boolean = lock.withLock {
        if (requests == 0 || start.elapsedNow().inWholeSeconds >= policy.seconds) {
            start = clock.markNow()
            attempts.clear()
            requests = 0
        }
        val used = attempts[subject] ?: 0
        if (requests >= policy.total || used >= policy.perSubject) return@withLock false
        attempts[subject] = used + 1
        requests++
        true
    }
}
