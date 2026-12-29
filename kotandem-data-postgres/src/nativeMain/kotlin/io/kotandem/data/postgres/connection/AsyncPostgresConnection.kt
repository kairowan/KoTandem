@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.kotandem.data.postgres.connection

import io.kotandem.data.error.DatabaseException
import io.kotandem.data.error.DatabaseUnavailable
import io.kotandem.data.error.CommitResultUnknown
import io.kotandem.data.postgres.connection.readiness.kt_poll_fd
import io.kotandem.data.statement.SqlResult
import io.kotandem.data.statement.SqlRow
import io.kotandem.data.stream.SqlRowSchema
import io.kotandem.data.transaction.AsyncSqlConnection
import io.kotandem.data.transaction.Isolation
import io.kotandem.data.transaction.PrimaryKeyRead
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.cstr
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import platform.posix.EINTR
import platform.posix.POLLIN
import platform.posix.POLLOUT
import kotlin.coroutines.ContinuationInterceptor
import kotlin.time.TimeSource

private const val CANCEL_DRAIN_TIMEOUT_MILLIS = 5_000L
// poll 在就绪时立即返回。超时只限制无流量时检查取消的间隔。
private const val SOCKET_WAIT_MILLIS = 10
private const val POLLING_FAILED = 0
private const val POLLING_READING = 1
private const val POLLING_WRITING = 2
private const val POLLING_OK = 3
private const val POLLING_ACTIVE = 4

/** 事件循环调度器可在自身的就绪队列中等待 libpq 读取。仅在挂起期间借用描述符，不读取或关闭它。 */
interface PostgresReadWaiter {
    suspend fun awaitReadable(fd: Int)
}

private fun pollSocket(handle: COpaquePointer, events: Int, timeoutMillis: Int): Int {
    val fd = pq.socket(handle)
    if (fd < 0) throw DatabaseUnavailable()
    val ready = kt_poll_fd(fd, events, timeoutMillis)
    if (ready == -EINTR) return 0
    if (ready < 0) throw DatabaseUnavailable()
    // 断线和挂起事件交还 libpq 处理，保留其建连切换及 SQLSTATE 分类。
    return ready
}

/** 普通池专用线程可就地短轮询，其他调度器和流式调用仍需切换到 IO 等待。 */
private suspend fun awaitSocket(handle: COpaquePointer, events: Int, selector: SocketSelector? = null): Int {
    // 短查询就绪时立即返回，超过 1 ms 的读等待交给池内共享的事件队列。
    val timeout = if (selector == null) SOCKET_WAIT_MILLIS else 1
    val context = currentCoroutineContext()
    val dispatcher = context[ContinuationInterceptor]
    if (events == POLLIN && dispatcher is PostgresReadWaiter) {
        context.ensureActive()
        val fd = pq.socket(handle)
        if (fd < 0) throw DatabaseUnavailable()
        dispatcher.awaitReadable(fd)
        context.ensureActive()
        return POLLIN
    }
    val ready = if (dispatcher === Dispatchers.IO || selector != null && dispatcher === selector.workerDispatcher) {
        context.ensureActive()
        pollSocket(handle, events, timeout)
    } else {
        withContext(Dispatchers.IO) { pollSocket(handle, events, timeout) }
    }
    if (ready == 0) {
        // 就绪通知已经恢复等待协程，避免持有行锁时再排一次调度队列。
        if (selector != null) selector.await(pq.socket(handle), events) else yield()
    }
    return ready
}

/**
 * 创建切换为非阻塞模式的独占连接；失败时关闭已打开的 PGconn。
 *
 * 建连仍经同步的 PQconnectdbParams 完成，普通连接池的 connect 回调尚无可挂起版本；
 * 流式查询与 COPY 的专用连接改用 [openAsyncConnectionCancellable]。
 */
// ponytail: 等 ConnectionPool 接受挂起建连后再去除这里的同步连接；当前只有专用流式连接可取消。
internal fun openAsyncConnection(
    info: String,
    reusePrimaryKeyReads: Boolean = false,
    selector: SocketSelector? = null,
    approved: List<String> = emptyList(),
    plans: List<String> = emptyList(),
): AsyncPostgresConnection {
    val handle = openConnection(info)
    try {
        if (pq.setNonBlocking(handle, 1) != 0) throw DatabaseUnavailable()
        return AsyncPostgresConnection(handle, reusePrimaryKeyReads, selector, approved, plans)
    } catch (error: Throwable) {
        pq.finish(handle)
        throw error
    }
}

/**
 * 通过 PQconnectStartParams/PQconnectPoll 等待独占非阻塞连接，每次轮询前检查协程取消并及时关闭 PGconn。
 *
 * connect_timeout、会话搜索路径和 statement_timeout 与普通连接一致。libpq 的主机名解析仍可能同步阻塞，
 * 该函数只保证连接套接字阶段的等待可取消。
 */
internal suspend fun openAsyncConnectionCancellable(info: String): AsyncPostgresConnection {
    val handle = memScoped {
        val keys = strings(listOf("dbname", "connect_timeout", "client_encoding", "options"))
        val values = strings(listOf(info, "5", "UTF8", "-c search_path=pg_catalog -c statement_timeout=5000"))
        pq.connectStartParams(keys, values, 1) ?: throw DatabaseUnavailable()
    }
    try {
        while (true) {
            currentCoroutineContext().ensureActive()
            when (pq.connectPoll(handle)) {
                POLLING_OK -> break
                POLLING_FAILED -> throw DatabaseUnavailable()
                POLLING_READING -> awaitSocket(handle, POLLIN)
                POLLING_WRITING -> awaitSocket(handle, POLLOUT)
                POLLING_ACTIVE -> yield()
                else -> throw DatabaseUnavailable()
            }
        }
        if (pq.status(handle) != CONNECTION_OK) throw DatabaseUnavailable()
        pq.setNoticeReceiver(handle, staticCFunction { _: COpaquePointer?, _: COpaquePointer? -> Unit }, null)
        if (pq.setNonBlocking(handle, 1) != 0) throw DatabaseUnavailable()
        return AsyncPostgresConnection(handle)
    } catch (error: Throwable) {
        pq.finish(handle)
        throw error
    }
}

/**
 * Project Name: KoTandem
 * Class Name: AsyncPostgresConnection
 * Description: 使用 libpq 非阻塞 API 等待独占连接的结果，协程取消时向数据库请求取消并排空剩余结果。
 *
 * 普通查询在释放 PGresult 前一次复制所有行；[streamAsync] 使用单行模式逐批复制，均不保留原生指针。
 */
internal class AsyncPostgresConnection(
    handle: COpaquePointer,
    reusePrimaryKeyReads: Boolean = false,
    private val selector: SocketSelector? = null,
    approved: List<String> = emptyList(),
    private val plans: List<String> = emptyList(),
) : PostgresConnection(handle, reusePrimaryKeyReads, approved), AsyncSqlConnection {
    private var pending = false
    private var unusable = false
    // 匹配只会顺序前进。准备状态属于当前 PGconn，DISCARD ALL 会删除全部具名计划。
    private var prepared = 0

    /** 仅供专用连接池在归还时检查是否仍处于可复用的空闲状态；下一次借用还会执行 DISCARD ALL。 */
    internal fun isReusableSession(): Boolean =
        !unusable && pq.status(handle) == CONNECTION_OK && pq.transactionStatus(handle) == IDLE

    override fun readyForReadOn(dispatcher: CoroutineDispatcher): Boolean =
        dispatcher is PostgresReadWaiter && reusePrimaryKeyReads && isReusableSession() && cleanSession()

    override suspend fun prepareForReuseAsync(): Boolean {
        if (unusable || pq.status(handle) != CONNECTION_OK || pq.transactionStatus(handle) != IDLE) return false
        if (cleanSession()) return true
        prepared = 0
        try {
            executeAsync("DISCARD ALL")
        } catch (failure: DatabaseException) {
            if (pq.status(handle) != CONNECTION_OK) return false
            throw failure
        } catch (failure: IllegalStateException) {
            if (pq.status(handle) != CONNECTION_OK) return false
            throw failure
        }
        return pq.transactionStatus(handle) == IDLE
    }

    override suspend fun beginAsync(): Unit = beginAsync(Isolation.DEFAULT)

    override suspend fun beginAsync(isolation: Isolation) {
        executeAsync(beginStatement(isolation))
        started(isolation)
    }

    override suspend fun savepointAsync(depth: Int) {
        executeAsync("SAVEPOINT kotandem_$depth")
    }

    override suspend fun rollbackToAsync(depth: Int) {
        executeAsync("ROLLBACK TO SAVEPOINT kotandem_$depth")
    }

    override suspend fun releaseAsync(depth: Int) {
        executeAsync("RELEASE SAVEPOINT kotandem_$depth")
    }

    override suspend fun readByIdAsync(read: PrimaryKeyRead<*>): SqlResult {
        val rows = executeAsync(read.sql, listOf(read.parameter().encoded), primaryKey = reusePrimaryKeyReads)
        check(pq.transactionStatus(handle) == IDLE) { "PostgreSQL connection not idle" }
        if (reusePrimaryKeyReads) primaryKeyPlan = read.sql
        return rows
    }

    override suspend fun queryAsync(sql: String, parameters: List<String?>): List<List<String?>> =
        fetchAsync(sql, parameters).values

    override suspend fun fetchAsync(sql: String, parameters: List<String?>): SqlResult {
        require(sql.isNotBlank() && '\u0000' !in sql)
        val rows = executeAsync(sql, parameters)
        check(pq.transactionStatus(handle) == IN_TRANSACTION) { "Transaction ended unexpectedly" }
        return rows
    }

    override suspend fun commitAsync() {
        // 即使调用方捕获了 SQL 异常，也不能把已中止事务的 ROLLBACK 当作提交成功。
        check(pq.transactionStatus(handle) == IN_TRANSACTION) { "PostgreSQL transaction aborted" }
        executeAsync("COMMIT", expectedCommand = "COMMIT")
    }

    override suspend fun rollbackAsync() {
        executeAsync("ROLLBACK")
    }

    /**
     * 在独立的只读事务中按 libpq 单行模式读取结果，最多缓冲 batchSize 行后通过回调交付。
     *
     * 达到 maxRows 时先交付已读批次，再取消并排空剩余结果；若排空失败就标记连接不可复用并由专用池关闭。
     * 取消或回调异常时同样先取消并排空，随后事务回滚，复用前的检查决定连接保留还是淘汰。
     */
    internal suspend fun streamAsync(
        sql: String,
        parameters: List<String?>,
        batchSize: Int,
        maxRows: Long,
        onRows: suspend (List<SqlRow>) -> Unit,
    ) {
        if (unusable) throw DatabaseUnavailable()
        currentCoroutineContext().ensureActive()
        executeAsync("BEGIN READ ONLY")
        var primary: Throwable? = null
        try {
            streamReadOnly(sql, parameters, batchSize, maxRows, onRows)
        } catch (error: Throwable) {
            primary = error
            throw error
        } finally {
            if (!unusable) {
                try {
                    withContext(NonCancellable) { executeAsync("ROLLBACK") }
                } catch (cleanup: Throwable) {
                    unusable = true
                    if (primary != null) primary.addSuppressed(cleanup) else throw cleanup
                }
            }
        }
        currentCoroutineContext().ensureActive()
    }

    private suspend fun streamReadOnly(
        sql: String,
        parameters: List<String?>,
        batchSize: Int,
        maxRows: Long,
        onRows: suspend (List<SqlRow>) -> Unit,
    ) {
        if (unusable) throw DatabaseUnavailable()
        currentCoroutineContext().ensureActive()
        try {
            sendStreamQuery(sql, parameters)
            readSingleRowResults(batchSize, maxRows, onRows)
        } catch (error: Throwable) {
            if (pending) {
                val recovery = try {
                    withContext(NonCancellable + Dispatchers.IO) { recoverCancelledQuery() }
                    null
                } catch (failure: Throwable) {
                    failure
                }
                if (recovery != null) {
                    unusable = true
                    error.addSuppressed(recovery)
                }
            }
            if (error is DatabaseException && error.invalidatesConnection) unusable = true
            throw error
        }
    }

    private suspend fun sendStreamQuery(sql: String, parameters: List<String?>) {
        memScoped {
            val values = if (parameters.isEmpty()) null else strings(parameters)
            if (pq.sendQueryParams(handle, sql.cstr.ptr, parameters.size, null, values, null, null, 0) != 1) {
                unusable = true
                if (pq.status(handle) != CONNECTION_OK) throw DatabaseUnavailable()
                error("PostgreSQL query failed to start")
            }
        }
        pending = true
        if (pq.setSingleRowMode(handle) != 1) error("PostgreSQL single-row mode failed")
        flushOutput()
    }

    private suspend fun readSingleRowResults(
        batchSize: Int,
        maxRows: Long,
        onRows: suspend (List<SqlRow>) -> Unit,
    ) {
        var schema: SqlRowSchema? = null
        var completed = false
        var readRows = 0L
        var failure: Throwable? = null
        var limitReached = false
        val batch = ArrayList<SqlRow>(minOf(batchSize, 256))
        while (true) {
            val result = awaitResultOrNull() ?: break
            try {
                if (failure == null) {
                    if (completed) error("Unexpected PostgreSQL results")
                    when (pq.resultStatus(result)) {
                        SINGLE_TUPLE -> {
                            if (schema == null) schema = streamSchema(result)
                            batch.add(streamRow(result, checkNotNull(schema)))
                            readRows++
                            if (batch.size >= batchSize) {
                                onRows(batch)
                                batch.clear()
                                yield()
                            }
                            if (readRows >= maxRows) {
                                limitReached = true
                                break
                            }
                        }
                        TUPLES_OK -> {
                            if (schema == null) schema = streamSchema(result)
                            check(pq.rowCount(result) == 0) { "Unexpected PostgreSQL stream result" }
                            completed = true
                        }
                        COMMAND_OK -> completed = true
                        else -> failure = postgresFailure(handle, result)
                    }
                }
            } finally {
                pq.clear(result)
            }
        }
        if (limitReached) {
            if (batch.isNotEmpty()) {
                onRows(batch)
                batch.clear()
            }
            withContext(NonCancellable) {
                try {
                    recoverCancelledQuery()
                } catch (cleanup: Throwable) {
                    unusable = true
                }
            }
            return
        }
        pending = false
        if (batch.isNotEmpty()) {
            onRows(batch)
            batch.clear()
        }
        if (pq.status(handle) != CONNECTION_OK) {
            unusable = true
            throw DatabaseUnavailable()
        }
        failure?.let { throw it }
        check(completed) { "PostgreSQL stream returned no result" }
    }

    private suspend fun awaitResultOrNull(): COpaquePointer? {
        // 已缓存的结果直接取走。等待套接字就绪后须先消费输入，重复检查 busy 不会读取网络。
        if (pq.busy(handle) == 0) return pq.getResult(handle)
        var reads = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            if (pq.consume(handle) != 1) {
                unusable = true
                throw DatabaseUnavailable()
            }
            if (pq.busy(handle) == 0) break
            awaitSocket(handle, POLLIN, selector)
            if (++reads % 16 == 0) yield()
        }
        return pq.getResult(handle)
    }

    private fun streamSchema(result: COpaquePointer): SqlRowSchema {
        val columns = pq.columnCount(result)
        val names = List(columns) { index ->
            checkNotNull(pq.columnName(result, index)) { "Missing PostgreSQL column name" }.toKString()
        }
        return SqlRowSchema(names)
    }

    private fun streamRow(result: COpaquePointer, schema: SqlRowSchema): SqlRow {
        check(pq.rowCount(result) == 1) { "Unexpected PostgreSQL stream row count" }
        val columns = pq.columnCount(result)
        check(columns == schema.columns.size) { "PostgreSQL stream columns changed" }
        val values = List(columns) { column ->
            if (pq.isNull(result, 0, column) != 0) null
            else checkNotNull(pq.value(result, 0, column)).toKString()
        }
        return schema.row(values)
    }

    /**
     * 通过 COPY FROM STDIN 写入 CSV 行。事务内任何错误或取消都会淘汰本条连接，由关闭连接回滚未提交写入。
     */
    internal suspend fun copyInCsv(
        sql: String,
        width: Int,
        rows: Flow<List<String?>>,
        maxRows: Long,
        maxBytes: Long,
    ): Long {
        if (unusable) throw DatabaseUnavailable()
        currentCoroutineContext().ensureActive()
        executeAsync("BEGIN")
        try {
            sendCopyCommand(sql)
            val response = awaitResultOrNull() ?: error("PostgreSQL COPY returned no result")
            val status = pq.resultStatus(response)
            val failure = if (status == COPY_IN) null else postgresFailure(handle, response)
            pq.clear(response)
            if (failure != null) throw failure
            var rowCount = 0L
            var byteCount = 0L
            rows.collect { values ->
                currentCoroutineContext().ensureActive()
                if (values.size != width) throw IllegalArgumentException("Unexpected PostgreSQL copy row width")
                val bytes = encodeCsvRow(values).encodeToByteArray()
                if (rowCount + 1 > maxRows) throw IllegalStateException("PostgreSQL copy row limit exceeded")
                if (byteCount + bytes.size > maxBytes) throw IllegalStateException("PostgreSQL copy byte limit exceeded")
                putCopyData(bytes)
                rowCount++
                byteCount += bytes.size
            }
            currentCoroutineContext().ensureActive()
            putCopyEnd()
            flushOutput()
            finishCopyResult()
            currentCoroutineContext().ensureActive()
            commitCopy()
            return rowCount
        } catch (error: Throwable) {
            unusable = true
            withContext(NonCancellable) { cancelCopyQuery() }
            throw error
        }
    }

    /**
     * 通过 COPY TO STDOUT 逐行读取 CSV。超出上限、回调异常或取消时淘汰连接并取消服务器上的 COPY。
     */
    internal suspend fun copyOutCsv(
        sql: String,
        onRow: suspend (List<String?>) -> Unit,
        maxRows: Long,
        maxBytes: Long,
    ): Long {
        if (unusable) throw DatabaseUnavailable()
        currentCoroutineContext().ensureActive()
        executeAsync("BEGIN READ ONLY")
        try {
            sendCopyCommand(sql)
            val response = awaitResultOrNull() ?: error("PostgreSQL COPY returned no result")
            val status = pq.resultStatus(response)
            val failure = if (status == COPY_OUT) null else postgresFailure(handle, response)
            pq.clear(response)
            if (failure != null) throw failure
            var rowCount = 0L
            var byteCount = 0L
            var width: Int? = null
            while (true) {
                currentCoroutineContext().ensureActive()
                var length = 0
                var line: String? = null
                memScoped {
                    val buffer = alloc<CPointerVar<ByteVar>>()
                    length = pq.getCopyData(handle, buffer.ptr, 1)
                    if (length > 0) {
                        val pointer = checkNotNull(buffer.value)
                        try {
                            line = pointer.toKString()
                        } finally {
                            pq.free(pointer)
                        }
                    }
                }
                when {
                    length > 0 -> {
                        if (rowCount + 1 > maxRows) throw IllegalStateException("PostgreSQL copy row limit exceeded")
                        if (byteCount + length > maxBytes) throw IllegalStateException("PostgreSQL copy byte limit exceeded")
                        val fields = decodeCsvRow(checkNotNull(line))
                        val expected = width
                        if (expected == null) width = fields.size
                        else check(fields.size == expected) { "Unexpected PostgreSQL copy row width" }
                        onRow(fields)
                        rowCount++
                        byteCount += length
                    }
                    length == -1 -> break
                    length == -2 -> {
                        val result = awaitResultOrNull() ?: error("PostgreSQL copy failed")
                        try {
                            throw postgresFailure(handle, result)
                        } finally {
                            pq.clear(result)
                        }
                    }
                    else -> {
                        awaitSocket(handle, POLLIN)
                        if (pq.consume(handle) != 1) {
                            unusable = true
                            throw DatabaseUnavailable()
                        }
                        currentCoroutineContext().ensureActive()
                    }
                }
            }
            finishCopyResult()
            currentCoroutineContext().ensureActive()
            executeAsync("ROLLBACK")
            return rowCount
        } catch (error: Throwable) {
            unusable = true
            withContext(NonCancellable) { cancelCopyQuery() }
            throw error
        }
    }

    private suspend fun sendCopyCommand(sql: String) {
        memScoped {
            if (pq.sendQueryParams(handle, sql.cstr.ptr, 0, null, null, null, null, 0) != 1) {
                unusable = true
                if (pq.status(handle) != CONNECTION_OK) throw DatabaseUnavailable()
                error("PostgreSQL COPY failed to start")
            }
        }
        pending = true
        flushOutput()
    }

    private suspend fun putCopyData(bytes: ByteArray) {
        while (true) {
            currentCoroutineContext().ensureActive()
            val queued = bytes.usePinned { pinned ->
                pq.putCopyData(handle, pinned.addressOf(0), bytes.size)
            }
            when (queued) {
                1 -> return
                0 -> {
                    flushOutput()
                    currentCoroutineContext().ensureActive()
                    if (pq.consume(handle) != 1) {
                        unusable = true
                        throw DatabaseUnavailable()
                    }
                }
                else -> {
                    unusable = true
                    if (pq.status(handle) != CONNECTION_OK) throw DatabaseUnavailable()
                    error("PostgreSQL copy send failed")
                }
            }
        }
    }

    private suspend fun putCopyEnd() {
        while (true) {
            currentCoroutineContext().ensureActive()
            when (pq.putCopyEnd(handle, null)) {
                1 -> return
                0 -> flushOutput()
                else -> {
                    unusable = true
                    if (pq.status(handle) != CONNECTION_OK) throw DatabaseUnavailable()
                    error("PostgreSQL copy end failed")
                }
            }
        }
    }

    private suspend fun finishCopyResult() {
        var sawResult = false
        var failure: Throwable? = null
        while (true) {
            val result = awaitResultOrNull() ?: break
            sawResult = true
            try {
                if (failure == null && pq.resultStatus(result) != COMMAND_OK) {
                    failure = postgresFailure(handle, result)
                }
            } finally {
                pq.clear(result)
            }
        }
        pending = false
        if (pq.status(handle) != CONNECTION_OK) {
            unusable = true
            throw DatabaseUnavailable()
        }
        check(sawResult) { "PostgreSQL COPY returned no result" }
        failure?.let { throw it }
    }

    private suspend fun commitCopy() {
        try {
            commitAsync()
        } catch (error: Throwable) {
            unusable = true
            if (error is CommitResultUnknown) throw error
            val unknown = CommitResultUnknown(error)
            unknown.addSuppressed(error)
            throw unknown
        }
    }

    private suspend fun cancelCopyQuery() {
        val cancelHandle = pq.getCancel(handle) ?: return
        try {
            memScoped {
                val errorBuffer = allocArray<ByteVar>(256)
                pq.cancel(cancelHandle, errorBuffer, 256)
            }
        } finally {
            pq.freeCancel(cancelHandle)
        }
    }

    private suspend fun executeAsync(
        sql: String,
        parameters: List<String?> = emptyList(),
        expectedCommand: String? = null,
        primaryKey: Boolean = false,
    ): SqlResult = trackCommand(sql, expectedCommand) { index ->
        executeCommandAsync(sql, parameters, expectedCommand, primaryKey, index)
    }

    private suspend fun executeCommandAsync(
        sql: String,
        parameters: List<String?>,
        expectedCommand: String?,
        primaryKey: Boolean,
        index: Int,
    ): SqlResult {
        val previous = primaryKeyPlan
        primaryKeyPlan = null
        if (unusable) throw DatabaseUnavailable()
        currentCoroutineContext().ensureActive()
        try {
            val plan = if (index < 0) null else plans.getOrNull(index)
            if (plan != null && index >= prepared) {
                val sent = memScoped { pq.sendPrepare(handle, plan.cstr.ptr, sql.cstr.ptr, parameters.size, null) }
                readSentQuery(sent, null)
                prepared = index + 1
                currentCoroutineContext().ensureActive()
            }
            val sent = memScoped {
                val values = if (parameters.isEmpty()) null else strings(parameters)
                val name = plan ?: if (primaryKey && previous == sql) "" else null
                if (name != null) pq.sendQueryPrepared(handle, parameterText(name), parameters.size, values, null, null, 0)
                else pq.sendQueryParams(handle, sql.cstr.ptr, parameters.size, null, values, null, null, 0)
            }
            return readSentQuery(sent, expectedCommand)
        } catch (cancelled: CancellationException) {
            val recovery = try {
                withContext(NonCancellable + Dispatchers.IO) { recoverCancelledQuery() }
                null
            } catch (failure: Throwable) {
                failure
            }
            if (recovery != null) {
                unusable = true
                cancelled.addSuppressed(recovery)
            }
            throw cancelled
        } catch (failure: Throwable) {
            if (failure is DatabaseException && failure.invalidatesConnection) unusable = true
            throw failure
        }
    }

    private suspend fun readSentQuery(sent: Int, expectedCommand: String?): SqlResult {
        if (sent != 1) {
            unusable = true
            if (pq.status(handle) != CONNECTION_OK) throw DatabaseUnavailable()
            error("PostgreSQL query failed to start")
        }
        pending = true
        flushOutput()
        return readResults(expectedCommand)
    }

    private suspend fun flushOutput() {
        while (true) {
            val flushed = pq.flush(handle)
            if (flushed == 0) return
            if (flushed < 0) {
                unusable = true
                if (pq.status(handle) != CONNECTION_OK) throw DatabaseUnavailable()
                error("PostgreSQL query send failed")
            }
            // 发送缓冲区满时服务端也可能正在发送错误或通知，先消费可读事件。
            val events = awaitSocket(handle, POLLIN or POLLOUT)
            if (events and POLLIN != 0 && pq.consume(handle) != 1) {
                unusable = true
                throw DatabaseUnavailable()
            }
        }
    }

    private suspend fun readResults(expectedCommand: String?): SqlResult {
        val first = awaitResultOrNull()
        if (first == null) {
            pending = false
            if (pq.status(handle) != CONNECTION_OK) {
                unusable = true
                throw DatabaseUnavailable()
            }
            error("PostgreSQL query returned no result")
        }
        try {
            // 扩展协议只接受一条语句。异常多结果也要读到末尾，逐个释放，避免污染下一次借用。
            var extra = false
            while (true) {
                val next = awaitResultOrNull() ?: break
                pq.clear(next)
                extra = true
            }
            pending = false
            val parsed = postgresResult(handle, first, expectedCommand)
            check(!extra) { "Unexpected PostgreSQL results" }
            return parsed
        } finally {
            pq.clear(first)
        }
    }

    // 取消后不能留下未读结果：继续调用 PQconsumeInput/PQgetResult，直到空结果或超时。
    private suspend fun recoverCancelledQuery() {
        if (!pending) return
        val cancelHandle = pq.getCancel(handle)
        if (cancelHandle != null) {
            try {
                memScoped {
                    val errorBuffer = allocArray<ByteVar>(256)
                    pq.cancel(cancelHandle, errorBuffer, 256)
                }
            } finally {
                pq.freeCancel(cancelHandle)
            }
        }
        check(drainCancelledQuery()) { "PostgreSQL cancellation was not confirmed" }
        pending = false
    }

    private suspend fun drainCancelledQuery(): Boolean {
        val started = TimeSource.Monotonic.markNow()
        while (true) {
            var reads = 0
            while (pq.busy(handle) != 0) {
                if (pq.consume(handle) != 1) return false
                if (pq.busy(handle) != 0) {
                    if (started.elapsedNow().inWholeMilliseconds >= CANCEL_DRAIN_TIMEOUT_MILLIS) return false
                    awaitSocket(handle, POLLIN)
                    if (++reads % 16 == 0) yield()
                }
            }
            val result = pq.getResult(handle) ?: return pq.status(handle) == CONNECTION_OK
            pq.clear(result)
        }
    }
}
