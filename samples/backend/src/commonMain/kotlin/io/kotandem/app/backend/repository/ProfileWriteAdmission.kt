package io.kotandem.app.backend.repository

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * Project Name: KoTandem
 * Class Name: ProfileWriteAdmission
 * Description: 在借用数据库连接前限制同一用户的并发改名，为热点以外的操作留出借用机会。
 */
internal class ProfileWriteAdmission(
    fixedPoolSize: Int?,
    private val workers: CoroutineDispatcher? = null,
) {
    // 四连接池允许一笔更新和一笔准备，留出两个连接给鉴权及其他用户。
    private val limit = fixedPoolSize?.let { (it / 2 + it % 2).coerceIn(1, 3) } ?: 3
    private val lock = Mutex()
    private val slots = mutableMapOf<String, Slot>()
    // 只缓存少量已归还所有许可的空槽，不持有账号键或业务数据。
    private val spare = ArrayDeque<Slot>()
    private val spareLimit = (fixedPoolSize ?: 1).coerceIn(1, 16)

    /**
     * Project Name: KoTandem
     * Class Name: Slot
     * Description: 统计正在执行和等待许可的请求，最后一个离开时回收用户键。
     */
    private class Slot(limit: Int) {
        val permits = Semaphore(limit)
        var references = 0
    }

    suspend fun <T> execute(subject: String, block: suspend () -> T): T {
        // 在数据库工作线程上等待和归还写入许可，热点队列推进无需先切回 HTTP 线程。
        return if (workers == null) admitted(subject, block) else withContext(workers) { admitted(subject, block) }
    }

    private suspend fun <T> admitted(subject: String, block: suspend () -> T): T {
        val slot = lock.withLock {
            val current = slots.getOrPut(subject) { spare.removeLastOrNull() ?: Slot(limit) }
            current.references++
            current
        }
        try {
            return slot.permits.withPermit { block() }
        } finally {
            // 无竞争时清理不挂起，已取消的请求也能归还引用。
            if (!lock.tryLock()) withContext(NonCancellable) { lock.lock() }
            try {
                if (--slot.references == 0) {
                    slots.remove(subject)
                    if (spare.size < spareLimit && slot.permits.availablePermits == limit) spare.addLast(slot)
                }
            } finally {
                lock.unlock()
            }
        }
    }
}
