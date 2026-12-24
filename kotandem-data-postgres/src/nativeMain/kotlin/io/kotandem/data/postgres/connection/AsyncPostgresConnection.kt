@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.kotandem.data.postgres.connection

import io.kotandem.data.error.DatabaseException
import io.kotandem.data.error.DatabaseUnavailable
import io.kotandem.data.error.CommitResultUnknown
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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import platform.posix.POLLIN
import platform.posix.poll
import platform.posix.pollfd
import kotlin.time.TimeSource

private const val CANCEL_DRAIN_TIMEOUT_MILLIS = 5_000L
// ponytail: 套接字无可读数据时用可取消的 1 毫秒轮询，后续可接入事件驱动的读写等待。
private const val POLL_DELAY_MILLIS = 1L
private const val POLLING_FAILED = 0
private const val POLLING_READING = 1
private const val POLLING_WRITING = 2
private const val POLLING_OK = 3
private const val POLLING_ACTIVE = 4

/**
 * 创建切换为非阻塞模式的独占连接；失败时关闭已打开的 PGconn。
 *
 * 建连仍经同步的 PQconnectdbParams 完成，普通连接池的 connect 回调尚无可挂起版本；
 * 流式查询与 COPY 的专用连接改用 [openAsyncConnectionCancellable]。
 */
// ponytail: 等 ConnectionPool 接受挂起建连后再去除这里的同步连接；当前只有专用流式连接可取消。
internal fun openAsyncConnection(info: String): AsyncPostgresConnection {
    val handle = openConnection(info)
    try {
        if (pq.setNonBlocking(handle, 1) != 0) throw DatabaseUnavailable()
        return AsyncPostgresConnection(handle)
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
                POLLING_ACTIVE, POLLING_READING, POLLING_WRITING -> delay(POLL_DELAY_MILLIS)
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
internal class AsyncPostgresConnection(handle: COpaquePointer) : PostgresConnection(handle), AsyncSqlConnection {
    private var pending = false
    private var unusable = false

    /** 仅供专用连接池在归还时检查是否仍处于可复用的空闲状态；下一次借用还会执行 DISCARD ALL。 */
    internal fun isReusableSession(): Boolean =
        !unusable && pq.status(handle) == CONNECTION_OK && pq.transactionStatus(handle) == IDLE

    override suspend fun prepareForReuseAsync(): Boolean {
        if (unusable || pq.status(handle) != CONNECTION_OK || pq.transactionStatus(handle) != IDLE) return false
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
        val rows = executeAsync(read.sql, listOf(read.parameter().encoded))
        check(pq.transactionStatus(handle) == IDLE) { "PostgreSQL connection not idle" }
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
                    withContext(NonCancellable) { recoverCancelledQuery() }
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
        var reads = 0
        while (pq.busy(handle) != 0) {
            currentCoroutineContext().ensureActive()
            if (pq.consume(handle) != 1) {
                unusable = true
                throw DatabaseUnavailable()
            }
            if (pq.busy(handle) != 0) {
                currentCoroutineContext().ensureActive()
                if (hasBufferedSocketInput()) {
                    if (++reads % 16 == 0) yield()
                } else {
                    reads = 0
                    delay(POLL_DELAY_MILLIS)
                }
            }
        }
        return pq.getResult(handle)
    }

    // 连续可读时直接消费，避免每批数据都引入固定延迟。空闲时仍挂起，连续读取也定期让出线程。
    private fun hasBufferedSocketInput(): Boolean {
        val fd = pq.socket(handle)
        if (fd < 0) return false
        return memScoped {
            val descriptor = alloc<pollfd>()
            descriptor.fd = fd
            descriptor.events = POLLIN.convert()
            poll(descriptor.ptr, 1.convert(), 0) > 0
        }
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
                        if (pq.consume(handle) != 1) {
                            unusable = true
                            throw DatabaseUnavailable()
                        }
                        currentCoroutineContext().ensureActive()
                        if (hasBufferedSocketInput()) {
                            yield()
                        } else {
                            delay(POLL_DELAY_MILLIS)
                        }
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
    ): SqlResult {
        if (unusable) throw DatabaseUnavailable()
        currentCoroutineContext().ensureActive()
        try {
            return sendAndRead(sql, parameters, expectedCommand)
        } catch (cancelled: CancellationException) {
            val recovery = try {
                withContext(NonCancellable) { recoverCancelledQuery() }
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

    private suspend fun sendAndRead(
        sql: String,
        parameters: List<String?>,
        expectedCommand: String?,
    ): SqlResult {
        memScoped {
            val values = if (parameters.isEmpty()) null else strings(parameters)
            if (pq.sendQueryParams(handle, sql.cstr.ptr, parameters.size, null, values, null, null, 0) != 1) {
                unusable = true
                if (pq.status(handle) != CONNECTION_OK) throw DatabaseUnavailable()
                error("PostgreSQL query failed to start")
            }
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
            currentCoroutineContext().ensureActive()
            delay(POLL_DELAY_MILLIS)
        }
    }

    private suspend fun readResults(expectedCommand: String?): SqlResult {
        // ponytail: 完整结果一次复制，不提供慢消费者占用的流式默认路径。
        val results = mutableListOf<COpaquePointer>()
        try {
            while (true) {
                val result = awaitResultOrNull() ?: break
                results.add(result)
            }
            pending = false
            val first = results.firstOrNull()
            if (first == null) {
                if (pq.status(handle) != CONNECTION_OK) {
                    unusable = true
                    throw DatabaseUnavailable()
                }
                error("PostgreSQL query returned no result")
            }
            val parsed = postgresResult(handle, first, expectedCommand)
            check(results.size == 1) { "Unexpected PostgreSQL results" }
            return parsed
        } finally {
            for (result in results) pq.clear(result)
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
                    if (hasBufferedSocketInput()) {
                        if (++reads % 16 == 0) yield()
                    } else {
                        reads = 0
                        delay(POLL_DELAY_MILLIS)
                    }
                }
            }
            val result = pq.getResult(handle) ?: return pq.status(handle) == CONNECTION_OK
            pq.clear(result)
        }
    }
}
