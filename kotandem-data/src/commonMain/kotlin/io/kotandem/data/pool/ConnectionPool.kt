package io.kotandem.data.pool

import io.kotandem.core.logging.DatabaseOutcome
import io.kotandem.core.logging.PoolCapacity
import io.kotandem.core.logging.PoolChange
import io.kotandem.core.logging.PoolWait
import io.kotandem.core.logging.TransactionStatus
import io.kotandem.core.context.hasActiveTimer
import io.kotandem.core.context.requestContextOrNull
import io.kotandem.data.dialect.PostgresDialect
import io.kotandem.data.dialect.SqlDialect
import io.kotandem.data.error.ConnectionAcquireTimeout
import io.kotandem.data.error.AfterCommitFailed
import io.kotandem.data.error.CommitResultUnknown
import io.kotandem.data.error.DatabaseException
import io.kotandem.data.error.TransactionTimeout
import io.kotandem.data.statement.SqlTelemetry
import io.kotandem.data.statement.TransactionTrace
import io.kotandem.data.statement.databaseOutcome
import io.kotandem.data.statement.measure
import io.kotandem.data.transaction.AsyncSqlConnection
import io.kotandem.data.transaction.Database
import io.kotandem.data.transaction.Isolation
import io.kotandem.data.transaction.PrimaryKeyRead
import io.kotandem.data.transaction.Propagation
import io.kotandem.data.transaction.SingleReadConnection
import io.kotandem.data.transaction.SqlConnection
import io.kotandem.data.transaction.SqlSession
import io.kotandem.data.transaction.TransactionOwner
import io.kotandem.data.transaction.awaitBegin
import io.kotandem.data.transaction.awaitCommit
import io.kotandem.data.transaction.awaitPrepareForReuse
import io.kotandem.data.transaction.awaitReadById
import io.kotandem.data.transaction.awaitRollback
import kotlin.concurrent.Volatile
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.time.TimeSource
import kotlin.time.Duration
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Project Name: KoTandem
 * Class Name: ConnectionPool
 * Description: 按需创建有限数量的独占连接，检查复用状态并按空闲时间和总寿命回收连接。
 *
 * [acquireTimeoutMillis] 仅限制排队。[idleTimeoutMillis] 和 [maxLifetimeMillis] 各自为零时关闭对应限制。
 * 借用中达到寿命的连接在归还后关闭。调用方必须调用 [close] 停止后台回收。
 */
class ConnectionPool(
    private val capacity: Int,
    private val dispatcher: CoroutineDispatcher,
    private val acquireTimeoutMillis: Long = 5_000,
    private val idleTimeoutMillis: Long = 600_000,
    private val maxLifetimeMillis: Long = 1_800_000,
    private val clock: TimeSource = TimeSource.Monotonic,
    private val transactionTimeoutMillis: Long = 0,
    private val telemetry: SqlTelemetry? = null,
    override val dialect: SqlDialect = PostgresDialect,
    private val connect: () -> SqlConnection,
) : Database {
    /** 保留将连接工厂作为第四个位置参数传入的调用方式。 */
    constructor(capacity: Int, dispatcher: CoroutineDispatcher, acquireTimeoutMillis: Long, connect: () -> SqlConnection) :
        this(capacity, dispatcher, acquireTimeoutMillis, clock = TimeSource.Monotonic, connect = connect)

    /**
     * Project Name: KoTandem
     * Class Name: Entry
     * Description: 跟踪物理连接的固定寿命上限和每次归还后重新计算的空闲截止时间。
     */
    private class Entry(val connection: SqlConnection, val lifetime: Long) {
        var expiresAt = lifetime
    }

    private val started = clock.markNow()
    // 池和调度器在生命周期内不变。每次借用仍创建独立的事务绑定，Job 由 withContext 建立。
    private val owner = TransactionOwner(this)
    private val connectionContext = dispatcher + owner
    private val transactionKey = object : CoroutineContext.Key<TransactionBinding> {}
    private val slots = Semaphore(capacity)
    private val mutex = Mutex()
    private val idle = ArrayDeque<Entry>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var nextExpiry = Long.MAX_VALUE
    private var cleanupFailure: Throwable? = null
    private val maintenance = CoroutineScope(dispatcher).launch(start = CoroutineStart.LAZY) { expireIdle() }

    // 仅在互斥锁内单向切换，建连或探活结束后可单独复查，无需再次争用空闲队列。
    @Volatile
    private var closed = false

    init {
        require(acquireTimeoutMillis > 0 && transactionTimeoutMillis >= 0)
        require(idleTimeoutMillis in 0..Int.MAX_VALUE.toLong() && maxLifetimeMillis in 0..Int.MAX_VALUE.toLong())
        telemetry?.record(PoolCapacity(capacity))
    }

    override suspend fun <T> transaction(block: suspend SqlSession.() -> T): T =
        transaction(Propagation.REQUIRED, Isolation.DEFAULT, 0, block)

    override suspend fun <T> transaction(
        propagation: Propagation,
        isolation: Isolation,
        timeoutMillis: Long,
        block: suspend SqlSession.() -> T,
    ): T {
        require(timeoutMillis >= 0) { "Invalid transaction timeout" }
        val current = currentCoroutineContext()[transactionKey]
        if (current != null) {
            val session = checkNotNull(current.session) { "Inactive transaction" }
            session.checkOwner()
            if (propagation != Propagation.REQUIRES_NEW) {
                require(isolation == Isolation.DEFAULT || isolation == session.isolation) { "Conflicting isolation" }
                require(timeoutMillis == 0L) { "Cannot change the outer transaction timeout" }
                return if (propagation == Propagation.NESTED) session.nested(block) else session.withSession(block)
            }
        }
        val binding = TransactionBinding(transactionKey)
        val result = withConnection(binding) { connection, bound ->
            runTransaction(
                connection, bound, isolation, timeoutMillis.takeIf { it > 0 } ?: transactionTimeoutMillis,
                current?.session?.trace?.id, block,
            )
        }
        runAfterCommit(binding.afterCommit)
        return result
    }

    override suspend fun <T> readById(read: PrimaryKeyRead<T>): T {
        if (currentCoroutineContext()[transactionKey] != null) return super.readById(read)
        return withConnection(TransactionBinding(transactionKey), singleRead = true) { connection, binding ->
            if (connection is SingleReadConnection) {
                currentCoroutineContext().ensureActive()
                val deadline = requestContextOrNull()?.deadline
                if (deadline?.expired == true) throw TransactionTimeout()
                val rows = if (connection is AsyncSqlConnection && deadline != null && !deadline.hasActiveTimer()) {
                    val completed = withTimeoutOrNull(deadline.remainingMillis()) {
                        telemetry.measure(clock, read.sql, 1, null, 0) { connection.awaitReadById(read) }
                    }
                    if (completed == null) {
                        currentCoroutineContext().ensureActive()
                        throw TransactionTimeout()
                    }
                    completed
                } else {
                    telemetry.measure(clock, read.sql, 1, null, 0) { connection.awaitReadById(read) }
                }
                val result = read.decode(rows)
                currentCoroutineContext().ensureActive()
                if (deadline?.expired == true) throw TransactionTimeout()
                result
            } else {
                runTransaction(connection, binding) { read.execute(this) }
            }
        }
    }

    private suspend fun <T> withConnection(
        binding: TransactionBinding,
        singleRead: Boolean = false,
        action: suspend (SqlConnection, TransactionBinding) -> T,
    ): T {
        var acquired = false
        var ready = false
        fun releaseSlot() {
            if (!acquired) return
            acquired = false
            if (ready) telemetry?.record(PoolChange.RELEASED)
            slots.release()
        }
        try {
            telemetry?.record(PoolChange.WAITING)
            val waiting = telemetry?.let { clock.markNow() }
            fun report(outcome: DatabaseOutcome) {
                if (waiting != null) telemetry.record(PoolWait(waiting.elapsedNow().inWholeMicroseconds, outcome))
            }
            // 超时可能与获取许可同时发生，必须在超时作用域外归还已取得的许可。
            val requestDeadline = requestContextOrNull()?.deadline
            val requestRemaining = requestDeadline?.remaining
            if (requestRemaining != null && requestRemaining <= Duration.ZERO) {
                report(DatabaseOutcome.TIMEOUT)
                throw TransactionTimeout()
            }
            val waitMillis = if (requestRemaining == null) acquireTimeoutMillis
            else minOf(acquireTimeoutMillis, requestRemaining.inWholeMilliseconds.coerceAtLeast(1))
            val granted = try {
                currentCoroutineContext().ensureActive()
                // 有空位时不创建超时任务，只有真正排队的调用才需要定时器。
                if (slots.tryAcquire()) {
                    acquired = true
                } else {
                    withTimeoutOrNull(waitMillis) {
                        slots.acquire()
                        acquired = true
                    }
                }
            } catch (failure: Throwable) {
                // 调用方的截止时间到达也属于外部取消，不能计为池自身的排队超时。
                report(DatabaseOutcome.CANCELLED)
                throw failure
            }
            if (granted == null) {
                report(DatabaseOutcome.TIMEOUT)
                if (requestDeadline?.expired == true) {
                    // 调用方预算先到时报告请求期限，普通池排队超时仍使用可重试的准入错误。
                    throw TransactionTimeout()
                }
                throw ConnectionAcquireTimeout()
            }
            ready = true
            report(DatabaseOutcome.SUCCESS)
            val caller = currentCoroutineContext()[ContinuationInterceptor]
            val cached = if (singleRead && caller is CoroutineDispatcher && caller !== dispatcher) {
                takeReadyRead(caller)
            } else null
            if (cached != null) {
                // 已经取得连接。即使在进入 withContext 前被取消也必须归还或淘汰它。
                return useEntry(cached, binding) {
                    withContext(owner + binding) {
                        check(!closed) { "Database pool closed" }
                        action(cached.connection, binding)
                    }
                }
            }
            return withContext(connectionContext + binding) {
                try {
                    val entry = borrow()
                    useEntry(entry, binding) { action(entry.connection, binding) }
                } finally {
                    // 连接已回池或淘汰。立即唤醒下一位借用者，无需等待调用线程恢复。
                    releaseSlot()
                }
            }
        } finally {
            // 同线程读取、排队超时或派发前取消时，工作线程没有接管许可。
            releaseSlot()
        }
    }

    private fun takeReadyRead(caller: CoroutineDispatcher): Entry? {
        if (!mutex.tryLock()) return null
        try {
            val entry = idle.lastOrNull() ?: return null
            val connection = entry.connection
            if (closed || now() >= entry.expiresAt || connection !is AsyncSqlConnection ||
                connection !is SingleReadConnection || !connection.readyForReadOn(caller)
            ) return null
            idle.removeLast()
            telemetry?.record(PoolChange.IDLE_REMOVED)
            return entry
        } finally {
            mutex.unlock()
        }
    }

    private suspend inline fun <T> useEntry(entry: Entry, binding: TransactionBinding, action: () -> T): T {
        val result = try {
            action()
        } catch (error: Throwable) {
            // 异常时由池线程处理可能阻塞的会话清理和关闭。
            withContext(dispatcher + NonCancellable) {
                val reusable = !binding.retire && !(error is DatabaseException && error.invalidatesConnection)
                val keep = reusable && try {
                    entry.connection.awaitPrepareForReuse()
                } catch (check: Throwable) {
                    error.addSuppressed(check)
                    false
                }
                if (keep) recycle(entry) else cleanup(error) { retire(entry.connection) }
            }
            throw error
        }
        recycle(entry)
        return result
    }

    private fun now(): Long = started.elapsedNow().inWholeMilliseconds

    private fun deadline(timeout: Long): Long = if (timeout == 0L) Long.MAX_VALUE else now() + timeout

    private suspend fun borrow(): Entry {
        while (true) {
            currentCoroutineContext().ensureActive()
            val cached = mutex.withLock {
                check(!closed) { "Database pool closed" }
                idle.removeFirstOrNull()?.also { telemetry?.record(PoolChange.IDLE_REMOVED) }
            }
            val entry = cached ?: openEntry()
            try {
                val reusable = cached == null || (now() < entry.expiresAt && entry.connection.awaitPrepareForReuse())
                if (reusable && now() < entry.lifetime) {
                    // 建连和复用检查可能阻塞，此时应用可能已开始关闭。
                    currentCoroutineContext().ensureActive()
                    check(!closed) { "Database pool closed" }
                    return entry
                }
            } catch (error: Throwable) {
                cleanup(error) { retire(entry.connection) }
                throw error
            }
            retire(entry.connection)
        }
    }

    private fun openEntry(): Entry {
        val connection = try {
            connect()
        } catch (error: Throwable) {
            telemetry?.record(PoolChange.OPEN_FAILED)
            throw error
        }
        telemetry?.record(PoolChange.OPENED)
        return Entry(connection, deadline(maxLifetimeMillis))
    }

    private fun retire(connection: SqlConnection) {
        telemetry?.record(PoolChange.RETIRED)
        connection.close()
    }

    private suspend fun recycle(entry: Entry) {
        // 只有等待互斥锁时可能挂起。取消也必须归还或关闭连接，再释放名额。
        if (!mutex.tryLock()) withContext(NonCancellable) { mutex.lock() }
        try {
            if (!closed && now() < entry.lifetime) {
                entry.expiresAt = minOf(entry.lifetime, deadline(idleTimeoutMillis))
                idle.addLast(entry)
                telemetry?.record(PoolChange.IDLE_ADDED)
                if (entry.expiresAt < nextExpiry) {
                    maintenance.start()
                    wake.trySend(Unit)
                }
                return
            }
        } finally {
            mutex.unlock()
        }
        withContext(NonCancellable + dispatcher) { retire(entry.connection) }
    }

    // 每个池只有一个定时任务。新归还的连接可能更早过期，需唤醒任务重算截止时间。
    private suspend fun expireIdle() {
        while (true) {
            val due = mutex.withLock {
                nextExpiry = idle.minOfOrNull { it.expiresAt } ?: Long.MAX_VALUE
                nextExpiry
            }
            val remaining = due - now()
            when {
                due == Long.MAX_VALUE -> wake.receive()
                remaining > 0 -> withTimeoutOrNull(remaining) { wake.receive() }
                else -> slots.withPermit {
                    // 关闭物理连接期间仍占用一个名额，避免并发补建突破容量上限。
                    val expired = mutex.withLock {
                        val index = idle.indexOfFirst { it.expiresAt <= now() }
                        if (index < 0) null else idle.removeAt(index).also { telemetry?.record(PoolChange.IDLE_REMOVED) }
                    }
                    if (expired != null) {
                        try {
                            retire(expired.connection)
                        } catch (error: Throwable) {
                            // 后台回收没有请求调用方，首个清理错误由池关闭时交还给应用。
                            if (cleanupFailure == null) cleanupFailure = error
                        }
                    }
                }
            }
        }
    }

    private suspend fun <T> runTransaction(
        connection: SqlConnection,
        binding: TransactionBinding,
        isolation: Isolation = Isolation.DEFAULT,
        timeoutMillis: Long = transactionTimeoutMillis,
        parentId: Long? = null,
        block: suspend SqlSession.() -> T,
    ): T {
        currentCoroutineContext().ensureActive()
        val requestDeadline = requestContextOrNull()?.deadline
        if (requestDeadline?.expired == true) throw TransactionTimeout()
        val trace = telemetry?.let { TransactionTrace(it, clock, parentId) }
        val startedAt = trace?.clock?.markNow()
        var status = TransactionStatus.BEGIN_FAILED
        var outcome = DatabaseOutcome.SUCCESS
        var committed = false
        var committedValue: Any? = null
        var session: TransactionSession? = null
        try {
            // 仅复用能取消当前任务的请求定时器。手动安装的请求上下文仍需独立保护 BEGIN。
            val timedByRequest = requestDeadline?.hasActiveTimer() == true
            if (requestDeadline == null || timedByRequest) {
                connection.awaitBegin(isolation)
            } else {
                val begun = withTimeoutOrNull(requestDeadline.remainingMillis()) {
                    connection.awaitBegin(isolation)
                    true
                }
                if (begun == null) {
                    currentCoroutineContext().ensureActive()
                    throw TransactionTimeout()
                }
            }
            status = TransactionStatus.ROLLED_BACK
            currentCoroutineContext().ensureActive()
            val requestRemaining = requestDeadline?.remaining
            if (requestRemaining != null && requestRemaining <= Duration.ZERO) throw TransactionTimeout()
            val effectiveTimeout = if (requestRemaining == null) timeoutMillis
            else requestRemaining.inWholeMilliseconds.coerceAtLeast(1).let {
                if (timeoutMillis == 0L) it else minOf(timeoutMillis, it)
            }
            val start = now()
            fun checkDeadline() {
                if (effectiveTimeout > 0 && now() - start >= effectiveTimeout) throw TransactionTimeout()
            }
            suspend fun execute(): T {
                val current = TransactionSession(
                    connection, binding, currentCoroutineContext().job, isolation, ::checkDeadline, trace,
                    dialect = dialect,
                )
                session = current
                return current.run(block)
            }

            // 超时只包围业务块。同步驱动返回后复核期限，避免将已提交的事务报告为超时。
            val result = if (effectiveTimeout == 0L) {
                execute()
            } else if (timedByRequest && timeoutMillis == 0L) {
                // 保留事务自己的 Job 和子任务完成边界，显式事务时限仍由独立定时器执行。
                coroutineScope { execute() }
            } else {
                val completed = withTimeoutOrNull(effectiveTimeout) { true to execute() }
                if (completed == null) {
                    currentCoroutineContext().ensureActive()
                    throw TransactionTimeout()
                }
                completed.second
            }
            currentCoroutineContext().ensureActive()
            checkDeadline()
            status = TransactionStatus.COMMIT_UNKNOWN
            connection.awaitCommit()
            status = TransactionStatus.COMMITTED
            binding.afterCommit = session?.takeAfterCommitActions().orEmpty()
            committedValue = result
            committed = true
        } catch (error: Throwable) {
            outcome = error.databaseOutcome()
            if (status != TransactionStatus.BEGIN_FAILED) {
                try {
                    withContext(NonCancellable) { connection.awaitRollback() }
                } catch (cleanup: Throwable) {
                    if (status != TransactionStatus.COMMIT_UNKNOWN) status = TransactionStatus.ROLLBACK_FAILED
                    binding.retire = true
                    error.addSuppressed(cleanup)
                }
            } else {
                binding.retire = true
            }
            if (status == TransactionStatus.COMMIT_UNKNOWN) {
                binding.retire = true
                if (error is CommitResultUnknown) throw error
                val unknown = CommitResultUnknown(error)
                unknown.addSuppressed(error)
                throw unknown
            }
            throw error
        } finally {
            if (startedAt != null) trace.finish(startedAt, 0, status, outcome)
        }
        if (!committed) error("Missing committed transaction result")
        @Suppress("UNCHECKED_CAST")
        return committedValue as T
    }

    // 回调必须在连接已归还、事务绑定已离开当前协程之后执行，才可安全重入数据库。
    private suspend fun runAfterCommit(actions: List<suspend () -> Unit>) {
        if (actions.isEmpty()) return
        var callbackFailure: Throwable? = null
        val detached = currentCoroutineContext().minusKey(transactionKey)
        withContext(detached + NonCancellable) {
            for (callback in actions) {
                try {
                    callback()
                } catch (failure: Throwable) {
                    if (callbackFailure == null) callbackFailure = failure else callbackFailure.addSuppressed(failure)
                }
            }
        }
        callbackFailure?.let { throw AfterCommitFailed(it) }
    }

    override suspend fun close(): Unit = withContext(dispatcher + NonCancellable) {
        val connections = mutex.withLock {
            if (!closed) telemetry?.record(PoolCapacity(-capacity))
            closed = true
            idle.map {
                telemetry?.record(PoolChange.IDLE_REMOVED)
                it.connection
            }.also { idle.clear() }
        }
        maintenance.cancelAndJoin()
        var failure = mutex.withLock { cleanupFailure.also { cleanupFailure = null } }
        for (connection in connections) {
            try {
                retire(connection)
            } catch (error: Throwable) {
                if (failure == null) failure = error else failure.addSuppressed(error)
            }
        }
        failure?.let { throw it }
    }

    private fun cleanup(original: Throwable, action: () -> Unit) {
        try {
            action()
        } catch (error: Throwable) {
            original.addSuppressed(error)
        }
    }
}
