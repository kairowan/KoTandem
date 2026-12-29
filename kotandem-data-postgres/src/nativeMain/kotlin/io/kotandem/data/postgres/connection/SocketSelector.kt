@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.kotandem.data.postgres.connection

import io.kotandem.data.error.DatabaseUnavailable
import io.kotandem.data.postgres.connection.readiness.kt_open_queue
import io.kotandem.data.postgres.connection.readiness.kt_unwatch
import io.kotandem.data.postgres.connection.readiness.kt_wait
import io.kotandem.data.postgres.connection.readiness.kt_watch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import platform.posix.close

/** 等待期间由调用者独占套接字，取消时先撤销登记再归还连接。 */
private class SocketWait(val fd: Int, val events: Int, val ready: CompletableDeferred<Unit>)

/** 同一普通连接池的长等待共享一个 IO 任务。空闲时释放内核队列，不持有工作线程。 */
internal class SocketSelector(val workerDispatcher: CoroutineDispatcher = Dispatchers.IO) {
    private val owner = SupervisorJob()
    private val scope = CoroutineScope(owner + Dispatchers.IO)
    private val mutex = Mutex()
    private val pending = mutableMapOf<Long, SocketWait>()
    private var sequence = 0L
    private var queue = -1
    private var closed = false

    suspend fun await(fd: Int, events: Int) {
        val ready = CompletableDeferred<Unit>()
        val ticket = mutex.withLock {
            // 关闭期间已借出的事务仍可完成，后续等待退回单连接路径。
            if (closed) return
            val start = queue < 0
            if (start) {
                queue = kt_open_queue()
                if (queue < 0) throw DatabaseUnavailable()
            }
            val id = ++sequence
            if (kt_watch(queue, fd, events, id) != 0) {
                if (start) releaseQueue()
                throw DatabaseUnavailable()
            }
            pending[id] = SocketWait(fd, events, ready)
            if (start) scope.launch { collectReady() }
            id
        }
        try {
            ready.await()
        } finally {
            if (!ready.isCompleted) withContext(NonCancellable) {
                mutex.withLock { remove(ticket) }
            }
        }
    }

    private suspend fun collectReady() {
        while (true) {
            // 只有该任务能关闭队列。最后一个等待者取消时，最长 25 ms 后释放空队列。
            val ticket = kt_wait(queue)
            val ready = mutex.withLock {
                if (ticket < 0) {
                    val failed = pending.values.toList()
                    pending.clear()
                    releaseQueue()
                    for (wait in failed) wait.ready.completeExceptionally(DatabaseUnavailable())
                    return
                }
                val wait = remove(ticket)
                if (pending.isEmpty()) releaseQueue()
                wait to (queue < 0)
            }
            ready.first?.ready?.complete(Unit)
            if (ready.second) return
        }
    }

    private fun remove(ticket: Long): SocketWait? = pending.remove(ticket)?.also {
        kt_unwatch(queue, it.fd, it.events)
    }

    private fun releaseQueue() {
        close(queue)
        queue = -1
    }

    suspend fun shutdown() = withContext(NonCancellable) {
        val waits = mutex.withLock {
            closed = true
            val active = pending.keys.toList().mapNotNull { remove(it) }
            owner.complete()
            active
        }
        for (wait in waits) wait.ready.complete(Unit)
        owner.join()
    }
}
