package io.kotandem.data.outbox

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 消费端去重端口：以消息 ID 为单位至多执行一次业务副作用。
 *
 * 持久化适配器须在业务写入的同一事务内插入消息 ID（唯一约束）并只在提交后返回成功；重复 ID 返回 false。
 * 这样投递成功但确认前崩溃时，重投的消息不会再次产生副作用。内存实现仅用于测试。
 */
interface Inbox {
    /**
     * 首次处理 [message] 时执行 [block] 并记录消息 ID 后返回 true；已处理过则跳过 [block] 并返回 false。
     * [block] 抛错时不得记录消息 ID。实现须让记录与 [block] 的写入原子提交或一起回滚。
     */
    suspend fun process(message: OutboxMessage, block: suspend () -> Unit): Boolean
}

/** 单进程测试替身，用互斥锁串行化全部消息，不跨重启保留去重记录。 */
class InMemoryInbox : Inbox {
    private val lock = Mutex()
    private val processed = mutableSetOf<String>()

    override suspend fun process(message: OutboxMessage, block: suspend () -> Unit): Boolean = lock.withLock {
        if (message.id in processed) return@withLock false
        block()
        processed.add(message.id)
        true
    }
}
