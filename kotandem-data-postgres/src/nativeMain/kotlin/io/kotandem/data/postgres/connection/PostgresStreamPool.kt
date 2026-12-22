package io.kotandem.data.postgres.connection

import io.kotandem.data.error.ConnectionAcquireTimeout
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Project Name: KoTandem
 * Class Name: PostgresStreamPool
 * Description: 为流式查询与 COPY 维护独立的有限连接租约，控制并发、复用前清理并把异常连接淘汰。
 *
 * 与普通连接池分开计数。每次使用只借一条连接，直到调用方 block 返回、抛错或被取消才回收；
 * 已借出连接在池关闭时于归还阶段关闭。等待名额超过 [acquireTimeoutMillis] 抛出 ConnectionAcquireTimeout。
 */
internal class PostgresStreamPool(
    private val capacity: Int,
    private val acquireTimeoutMillis: Long,
    private val connect: suspend () -> AsyncPostgresConnection,
) {
    private val slots = Semaphore(capacity)
    private val mutex = Mutex()
    private val idle = ArrayDeque<AsyncPostgresConnection>()
    private var closed = false

    init {
        require(capacity > 0) { "Invalid stream capacity" }
        require(acquireTimeoutMillis > 0) { "Invalid stream acquire timeout" }
    }

    suspend fun <T> use(block: suspend (AsyncPostgresConnection) -> T): T {
        var acquired = false
        try {
            val granted = withTimeoutOrNull(acquireTimeoutMillis) {
                slots.acquire()
                acquired = true
            }
            if (granted == null) {
                currentCoroutineContext().ensureActive()
                throw ConnectionAcquireTimeout()
            }
            var connection: AsyncPostgresConnection? = null
            var failure: Throwable? = null
            try {
                connection = borrow()
                return block(connection)
            } catch (error: Throwable) {
                failure = error
                throw error
            } finally {
                val leased = connection
                if (leased != null) {
                    try {
                        recycle(leased)
                    } catch (cleanup: Throwable) {
                        if (failure != null) failure.addSuppressed(cleanup) else throw cleanup
                    }
                }
            }
        } finally {
            if (acquired) slots.release()
        }
    }

    suspend fun close(): Unit = withContext(NonCancellable) {
        val connections = mutex.withLock {
            if (closed) {
                emptyList()
            } else {
                closed = true
                idle.toList().also { idle.clear() }
            }
        }
        var failure: Throwable? = null
        for (connection in connections) {
            try {
                connection.close()
            } catch (error: Throwable) {
                if (failure == null) failure = error else failure.addSuppressed(error)
            }
        }
        failure?.let { throw it }
    }

    private suspend fun borrow(): AsyncPostgresConnection {
        while (true) {
            currentCoroutineContext().ensureActive()
            val cached = mutex.withLock {
                check(!closed) { "Database stream pool closed" }
                idle.removeFirstOrNull()
            }
            if (cached != null) {
                val reusable = try {
                    cached.prepareForReuseAsync()
                } catch (error: Throwable) {
                    closeWith(cached, error)
                    throw error
                }
                if (reusable) {
                    val open = mutex.withLock { !closed }
                    if (open) return cached
                    closeInNonCancellable(cached)
                    check(false) { "Database stream pool closed" }
                }
                closeInNonCancellable(cached)
                continue
            }
            val opened = connect()
            val accepted = mutex.withLock { !closed }
            if (accepted) return opened
            closeInNonCancellable(opened)
            check(false) { "Database stream pool closed" }
        }
    }

    private suspend fun recycle(connection: AsyncPostgresConnection) {
        var failure: Throwable? = null
        var stored = false
        withContext(NonCancellable) {
            if (connection.isReusableSession()) {
                stored = mutex.withLock {
                    if (closed) false else {
                        idle.addLast(connection)
                        true
                    }
                }
            }
        }
        if (stored) return
        withContext(NonCancellable) {
            try {
                connection.close()
            } catch (error: Throwable) {
                failure = error
            }
        }
        failure?.let { throw it }
    }

    private suspend fun closeWith(connection: AsyncPostgresConnection, primary: Throwable) {
        withContext(NonCancellable) {
            try {
                connection.close()
            } catch (error: Throwable) {
                primary.addSuppressed(error)
            }
        }
    }

    private suspend fun closeInNonCancellable(connection: AsyncPostgresConnection) {
        withContext(NonCancellable) { connection.close() }
    }
}
