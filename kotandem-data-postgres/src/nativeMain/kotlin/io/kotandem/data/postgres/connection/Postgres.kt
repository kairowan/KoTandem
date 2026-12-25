@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.kotandem.data.postgres.connection

import io.kotandem.data.pool.ConnectionPool
import io.kotandem.data.error.ConstraintKind
import io.kotandem.data.error.ConstraintViolation
import io.kotandem.data.error.DatabaseException
import io.kotandem.data.error.DatabaseUnavailable
import io.kotandem.data.error.DeadlockDetected
import io.kotandem.data.error.SerializationFailure
import io.kotandem.data.error.TransactionTimeout
import io.kotandem.data.dialect.PostgresDialect
import io.kotandem.data.postgres.connection.readiness.kt_poll_fd
import io.kotandem.data.statement.SqlResult
import io.kotandem.data.statement.SqlTelemetry
import io.kotandem.data.transaction.Database
import io.kotandem.data.transaction.Isolation
import io.kotandem.data.transaction.PrimaryKeyRead
import io.kotandem.data.transaction.SavepointConnection
import io.kotandem.data.transaction.SingleReadConnection
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.MemScope
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.cstr
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.set
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import platform.posix.POLLIN

internal const val CONNECTION_OK = 0
internal const val COMMAND_OK = 1
internal const val TUPLES_OK = 2
internal const val COPY_OUT = 3
internal const val COPY_IN = 4
internal const val SINGLE_TUPLE = 9
internal const val IDLE = 0
internal const val IN_TRANSACTION = 2
internal const val SQLSTATE = 'C'.code
internal val pq by lazy { Libpq() }

/**
 * 创建惰性连接池，调用方负责关闭。连接配置由应用注入，禁止向客户端和日志转发。
 * [idleTimeoutMillis] 从归还起计算，[maxLifetimeMillis] 从建连起计算，分别可设为零关闭对应限制。
 * [nonBlocking] 为 true 时使用 libpq 非阻塞查询；false 保留旧的同步驱动路径。
 * [reusePrimaryKeyReads] 仅在直连且生成的主键查询无会话副作用时开启。复用最近一条匿名预编译语句，
 * 连续成功的主键读不重置会话。带有修改会话的视图、函数、RLS 策略或事务代理时应保持默认关闭。
 * [streamCapacity] 限制独立流式连接的数量，默认 1；流式查询等待专用名额最多 [acquireTimeoutMillis]，
 * 不占用普通连接池名额，也始终使用独立异步连接而不受 [nonBlocking] 影响。
 */
fun postgres(
    connectionInfo: String,
    capacity: Int = 4,
    acquireTimeoutMillis: Long = 5_000,
    idleTimeoutMillis: Long = 600_000,
    maxLifetimeMillis: Long = 1_800_000,
    transactionTimeoutMillis: Long = 0,
    telemetry: SqlTelemetry? = null,
    nonBlocking: Boolean = true,
    streamCapacity: Int = 1,
    reusePrimaryKeyReads: Boolean = false,
): Database {
    require(connectionInfo.isNotBlank() && '\u0000' !in connectionInfo) { "Invalid database configuration" }
    require(streamCapacity > 0) { "Invalid stream capacity" }
    val selector = if (nonBlocking && capacity > 1) SocketSelector() else null
    val pool = ConnectionPool(
        capacity, Dispatchers.IO, acquireTimeoutMillis, idleTimeoutMillis, maxLifetimeMillis,
        transactionTimeoutMillis = transactionTimeoutMillis, telemetry = telemetry,
        dialect = PostgresDialect,
    ) {
        if (nonBlocking) openAsyncConnection(connectionInfo, reusePrimaryKeyReads, selector)
        else PostgresConnection(openConnection(connectionInfo), reusePrimaryKeyReads)
    }
    return PostgresDatabase(
        pool,
        PostgresStreamPool(streamCapacity, acquireTimeoutMillis) {
            openAsyncConnectionCancellable(connectionInfo)
        },
        selector,
    )
}

/**
 * 显式创建使用 libpq 非阻塞 API 的连接池；参数和资源归属与 [postgres] 相同。
 * 连接池在协程取消或达到期限时取消数据库语句并排空结果，随后决定是否淘汰连接。
 */
fun postgresAsync(
    connectionInfo: String,
    capacity: Int = 4,
    acquireTimeoutMillis: Long = 5_000,
    idleTimeoutMillis: Long = 600_000,
    maxLifetimeMillis: Long = 1_800_000,
    transactionTimeoutMillis: Long = 0,
    telemetry: SqlTelemetry? = null,
    streamCapacity: Int = 1,
    reusePrimaryKeyReads: Boolean = false,
): Database = postgres(
    connectionInfo, capacity, acquireTimeoutMillis, idleTimeoutMillis, maxLifetimeMillis,
    transactionTimeoutMillis, telemetry, nonBlocking = true, streamCapacity = streamCapacity,
    reusePrimaryKeyReads = reusePrimaryKeyReads,
)

internal fun MemScope.strings(values: List<String?>): Strings {
    val array = allocArray<CPointerVar<ByteVar>>(values.size + 1)
    values.forEachIndexed { index, value ->
        require(value == null || '\u0000' !in value) { "NUL in text parameter" }
        array[index] = value?.cstr?.getPointer(this)
    }
    array[values.size] = null
    return array
}

internal fun openConnection(info: String): COpaquePointer = memScoped {
    val keys = strings(listOf("dbname", "connect_timeout", "client_encoding", "options"))
    val values = strings(listOf(info, "5", "UTF8", "-c search_path=pg_catalog -c statement_timeout=5000"))
    val handle = pq.connect(keys, values, 1) ?: error("PostgreSQL allocation failed")
    try {
        if (pq.status(handle) != CONNECTION_OK) throw DatabaseUnavailable()
        // 默认通知可能将服务端消息写到 stderr。
        pq.setNoticeReceiver(handle, staticCFunction { _: COpaquePointer?, _: COpaquePointer? -> Unit }, null)
        handle
    } catch (error: Throwable) {
        pq.finish(handle)
        throw error
    }
}

/**
 * Project Name: KoTandem
 * Class Name: PostgresConnection
 * Description: 独占一个 PGconn，以文本参数执行单条语句并在释放结果前复制所有返回值。
 */
internal open class PostgresConnection(
    protected val handle: COpaquePointer,
    protected val reusePrimaryKeyReads: Boolean = false,
) : SingleReadConnection, SavepointConnection {
    // 只有独立主键读成功且已回到 IDLE 才保留此标记。任意其他命令和失败均回到完整清理路径。
    protected var primaryKeyPlan: String? = null

    protected fun cleanReadSession(): Boolean {
        if (primaryKeyPlan == null) return false
        val fd = pq.socket(handle)
        if (fd < 0) return false
        // 空闲连接上已有输入、挂断或错误时仍通过 DISCARD 探活。
        return kt_poll_fd(fd, POLLIN, 0, null) == 0
    }

    override fun prepareForReuse(): Boolean {
        if (pq.status(handle) != CONNECTION_OK || pq.transactionStatus(handle) != IDLE) return false
        if (cleanReadSession()) return true
        // 清理会话本身就是一次往返。连接在空闲期间断开时，可在任何业务语句执行前替换。
        try {
            execute("DISCARD ALL")
        } catch (failure: DatabaseException) {
            if (pq.status(handle) != CONNECTION_OK) return false
            throw failure
        } catch (failure: IllegalStateException) {
            if (pq.status(handle) != CONNECTION_OK) return false
            throw failure
        }
        return pq.transactionStatus(handle) == IDLE
    }

    override fun begin(): Unit = begin(Isolation.DEFAULT)

    override fun begin(isolation: Isolation) {
        execute(beginStatement(isolation))
    }

    override fun savepoint(depth: Int) {
        execute("SAVEPOINT kotandem_$depth")
    }

    override fun rollbackTo(depth: Int) {
        execute("ROLLBACK TO SAVEPOINT kotandem_$depth")
    }

    override fun release(depth: Int) {
        execute("RELEASE SAVEPOINT kotandem_$depth")
    }

    override fun readById(read: PrimaryKeyRead<*>): SqlResult {
        val rows = execute(read.sql, listOf(read.parameter().encoded), primaryKey = reusePrimaryKeyReads)
        check(pq.transactionStatus(handle) == IDLE) { "PostgreSQL connection not idle" }
        if (reusePrimaryKeyReads) primaryKeyPlan = read.sql
        return rows
    }

    override fun query(sql: String, parameters: List<String?>): List<List<String?>> = fetch(sql, parameters).values

    override fun fetch(sql: String, parameters: List<String?>): SqlResult {
        require(sql.isNotBlank() && '\u0000' !in sql)
        val rows = execute(sql, parameters)
        check(pq.transactionStatus(handle) == IN_TRANSACTION) { "Transaction ended unexpectedly" }
        return rows
    }

    override fun commit() {
        // 即使调用方捕获了 SQL 异常，也不能把已中止事务的 ROLLBACK 当作提交成功。
        check(pq.transactionStatus(handle) == IN_TRANSACTION) { "PostgreSQL transaction aborted" }
        execute("COMMIT", expectedCommand = "COMMIT")
    }

    override fun rollback() {
        execute("ROLLBACK")
    }

    override fun close() {
        pq.finish(handle)
    }

    internal fun listen(channel: String) {
        require(channel.matches(Regex("[a-z][a-z0-9_]{0,62}"))) { "Invalid notification channel" }
        execute("LISTEN \"$channel\"")
    }

    private fun execute(
        sql: String,
        parameters: List<String?> = emptyList(),
        expectedCommand: String? = null,
        primaryKey: Boolean = false,
    ): SqlResult = memScoped {
        val previous = primaryKeyPlan
        primaryKeyPlan = null
        val values = if (parameters.isEmpty()) null else strings(parameters)
        // PQexecParams 在同一次往返解析并执行匿名语句，只有连续命中时才单独绑定。
        val result = if (primaryKey && previous == sql) {
            pq.execPrepared(handle, "".cstr.ptr, 1, values, null, null, 0)
        } else {
            pq.exec(handle, sql.cstr.ptr, parameters.size, null, values, null, null, 0)
        } ?: run {
            if (pq.status(handle) != CONNECTION_OK) throw DatabaseUnavailable()
            error("PostgreSQL execution failed")
        }
        try {
            postgresResult(handle, result, expectedCommand)
        } finally {
            pq.clear(result)
        }
    }
}

internal fun beginStatement(isolation: Isolation): String = when (isolation) {
    Isolation.DEFAULT -> "BEGIN"
    Isolation.READ_COMMITTED -> "BEGIN ISOLATION LEVEL READ COMMITTED"
    Isolation.REPEATABLE_READ -> "BEGIN ISOLATION LEVEL REPEATABLE READ"
    Isolation.SERIALIZABLE -> "BEGIN ISOLATION LEVEL SERIALIZABLE"
}

/** 在释放 PGresult 前复制列名与全部文本值，保持同步与异步路径的分类一致。 */
internal fun postgresResult(
    handle: COpaquePointer,
    result: COpaquePointer,
    expectedCommand: String? = null,
): SqlResult {
    if (expectedCommand != null) {
        check(pq.command(result)?.toKString() == expectedCommand) { "PostgreSQL commit not confirmed" }
    }
    return when (pq.resultStatus(result)) {
        COMMAND_OK -> SqlResult(emptyList(), emptyList())
        TUPLES_OK -> {
            val columns = pq.columnCount(result)
            val names = List(columns) { checkNotNull(pq.columnName(result, it)).toKString() }
            val rows = List(pq.rowCount(result)) { row ->
                List(columns) { column ->
                    if (pq.isNull(result, row, column) != 0) null
                    else checkNotNull(pq.value(result, row, column)).toKString()
                }
            }
            SqlResult(names, rows)
        }
        else -> throw postgresFailure(handle, result)
    }
}

/** 仅按 SQLSTATE 和连接状态分类，不把数据库原始错误文本带入对外异常。 */
internal fun postgresFailure(handle: COpaquePointer, result: COpaquePointer): Throwable {
    val state = pq.resultErrorField(result, SQLSTATE)?.toKString()
    if (pq.status(handle) != CONNECTION_OK || state?.startsWith("08") == true || state == "57P01") {
        return DatabaseUnavailable()
    }
    return when {
        state == "23505" -> ConstraintViolation(ConstraintKind.UNIQUE)
        state == "23503" -> ConstraintViolation(ConstraintKind.FOREIGN_KEY)
        state == "23502" -> ConstraintViolation(ConstraintKind.NOT_NULL)
        state == "23514" -> ConstraintViolation(ConstraintKind.CHECK)
        state?.startsWith("23") == true -> ConstraintViolation(ConstraintKind.OTHER)
        state == "40001" -> SerializationFailure()
        state == "40P01" -> DeadlockDetected()
        state == "57014" -> TransactionTimeout()
        else -> IllegalStateException("PostgreSQL statement failed")
    }
}
