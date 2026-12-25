package io.kotandem.app.backend.repository

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * Project Name: KoTandem
 * Class Name: ProfileWriteAdmission
 * Description: 在借用数据库连接前限制同一用户的并发改名，允许两笔后续事务并行准备。
 */
internal class ProfileWriteAdmission {
    private val lock = Mutex()
    private val slots = mutableMapOf<String, Slot>()

    /**
     * Project Name: KoTandem
     * Class Name: Slot
     * Description: 统计正在执行和等待许可的请求，最后一个离开时回收用户键。
     */
    private class Slot {
        val permits = Semaphore(3)
        var references = 0
    }

    suspend fun <T> execute(subject: String, block: suspend () -> T): T {
        val slot = lock.withLock { slots.getOrPut(subject) { Slot() }.also { it.references++ } }
        try {
            return slot.permits.withPermit { block() }
        } finally {
            withContext(NonCancellable) {
                lock.withLock {
                    if (--slot.references == 0) slots.remove(subject)
                }
            }
        }
    }
}
