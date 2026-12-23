@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.experimental.ExperimentalNativeApi::class)

package io.kotandem.data.sqlite.connection

import io.kotandem.data.error.ConstraintKind
import io.kotandem.data.error.ConstraintViolation
import io.kotandem.data.error.DatabaseUnavailable
import io.kotandem.data.error.SerializationFailure
import io.kotandem.data.dialect.SqliteDialect
import io.kotandem.data.pool.ConnectionPool
import io.kotandem.data.statement.SqlResult
import io.kotandem.data.statement.SqlTelemetry
import io.kotandem.data.transaction.Database
import io.kotandem.data.transaction.Isolation
import io.kotandem.data.transaction.SavepointConnection
import io.kotandem.data.transaction.SqlConnection
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.COpaquePointerVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.alloc
import kotlinx.cinterop.cstr
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import platform.posix.RTLD_LOCAL
import platform.posix.RTLD_NOW
import platform.posix.dlopen
import platform.posix.dlsym
import platform.posix.getenv
import kotlin.native.Platform

private typealias CString = CPointer<ByteVar>

private const val SQLITE_OK = 0
private const val SQLITE_ROW = 100
private const val SQLITE_DONE = 101
private const val SQLITE_NULL = 5
private const val SQLITE_BUSY = 5
private const val SQLITE_LOCKED = 6
private const val SQLITE_CONSTRAINT = 19
private const val SQLITE_CONSTRAINT_CHECK = 275
private const val SQLITE_CONSTRAINT_FOREIGNKEY = 787
private const val SQLITE_CONSTRAINT_NOTNULL = 1299
private const val SQLITE_CONSTRAINT_PRIMARYKEY = 1555
private const val SQLITE_CONSTRAINT_UNIQUE = 2067
private const val SQLITE_OPEN_READWRITE = 2
private const val SQLITE_OPEN_CREATE = 4
private const val SQLITE_OPEN_FULLMUTEX = 0x10000

// 共享仓储在 ManagedColumns 中使用 PostgreSQL 表达式；SQLite 适配器在驱动边界替换为等价表达式。
private const val POSTGRES_NOW_MILLIS = "floor(extract(epoch from statement_timestamp()) * 1000)::bigint"
private const val SQLITE_NOW_MILLIS =
    "CAST(strftime('%s', 'now') AS INTEGER) * 1000 + CAST(substr(strftime('%f', 'now'), 4) AS INTEGER)"

/** 按 SQLite 3 的 C ABI 动态加载所需符号，不在模块加载时要求本机存在数据库库。 */
private class SqliteLibrary {
    private val handle = run {
        val path = getenv("KOTANDEM_SQLITE")?.toKString()
        require(path == null || path.startsWith('/')) { "KOTANDEM_SQLITE must be an absolute path" }
        val library = path ?: when (Platform.osFamily) {
            kotlin.native.OsFamily.MACOSX -> "/usr/lib/libsqlite3.dylib"
            else -> "libsqlite3.so.0"
        }
        dlopen(library, RTLD_NOW or RTLD_LOCAL) ?: error("Cannot load SQLite 3")
    }

    private fun symbol(name: String): COpaquePointer = dlsym(handle, name) ?: error("Missing SQLite symbol: $name")

    val open = symbol("sqlite3_open_v2")
        .reinterpret<CFunction<(CString?, CPointer<COpaquePointerVar>?, Int, CString?) -> Int>>()
    val close = symbol("sqlite3_close_v2").reinterpret<CFunction<(COpaquePointer?) -> Int>>()
    val busyTimeout = symbol("sqlite3_busy_timeout").reinterpret<CFunction<(COpaquePointer?, Int) -> Int>>()
    val prepare = symbol("sqlite3_prepare_v2").reinterpret<CFunction<(
        COpaquePointer?, CString?, Int, CPointer<COpaquePointerVar>?, COpaquePointer?,
    ) -> Int>>()
    val finalize = symbol("sqlite3_finalize").reinterpret<CFunction<(COpaquePointer?) -> Int>>()
    val step = symbol("sqlite3_step").reinterpret<CFunction<(COpaquePointer?) -> Int>>()
    val columnCount = symbol("sqlite3_column_count").reinterpret<CFunction<(COpaquePointer?) -> Int>>()
    val columnName = symbol("sqlite3_column_name").reinterpret<CFunction<(COpaquePointer?, Int) -> CString?>>()
    val columnType = symbol("sqlite3_column_type").reinterpret<CFunction<(COpaquePointer?, Int) -> Int>>()
    val columnText = symbol("sqlite3_column_text")
        .reinterpret<CFunction<(COpaquePointer?, Int) -> CPointer<ByteVar>?>>()
    val bindNull = symbol("sqlite3_bind_null").reinterpret<CFunction<(COpaquePointer?, Int) -> Int>>()
    val bindText = symbol("sqlite3_bind_text")
        .reinterpret<CFunction<(COpaquePointer?, Int, CString?, Int, COpaquePointer?) -> Int>>()
    val bindParameterCount = symbol("sqlite3_bind_parameter_count").reinterpret<CFunction<(COpaquePointer?) -> Int>>()
    val bindParameterIndex = symbol("sqlite3_bind_parameter_index")
        .reinterpret<CFunction<(COpaquePointer?, CString?) -> Int>>()
    val autocommit = symbol("sqlite3_get_autocommit").reinterpret<CFunction<(COpaquePointer?) -> Int>>()
    val extendedErrcode = symbol("sqlite3_extended_errcode").reinterpret<CFunction<(COpaquePointer?) -> Int>>()
    val extendedResultCodes = symbol("sqlite3_extended_result_codes")
        .reinterpret<CFunction<(COpaquePointer?, Int) -> Int>>()
}

private val sqliteLibrary by lazy { SqliteLibrary() }

private fun sqliteFailure(code: Int): Throwable = when (code) {
    SQLITE_BUSY, SQLITE_LOCKED -> SerializationFailure()
    SQLITE_CONSTRAINT_UNIQUE, SQLITE_CONSTRAINT_PRIMARYKEY -> ConstraintViolation(ConstraintKind.UNIQUE)
    SQLITE_CONSTRAINT_FOREIGNKEY -> ConstraintViolation(ConstraintKind.FOREIGN_KEY)
    SQLITE_CONSTRAINT_NOTNULL -> ConstraintViolation(ConstraintKind.NOT_NULL)
    SQLITE_CONSTRAINT_CHECK -> ConstraintViolation(ConstraintKind.CHECK)
    SQLITE_CONSTRAINT -> ConstraintViolation(ConstraintKind.OTHER)
    else -> if ((code and 0xFF) == SQLITE_CONSTRAINT) {
        ConstraintViolation(ConstraintKind.OTHER)
    } else {
        IllegalStateException("SQLite operation failed ($code)")
    }
}

private fun sqlitePath(path: String): String {
    require(path.isNotBlank() && '\u0000' !in path) { "Invalid SQLite path" }
    return path
}

private fun openSqlite(path: String): COpaquePointer = memScoped {
    val database = alloc<COpaquePointerVar>()
    val flags = SQLITE_OPEN_READWRITE or SQLITE_OPEN_CREATE or SQLITE_OPEN_FULLMUTEX
    val code = sqliteLibrary.open(path.cstr.getPointer(this), database.ptr, flags, null)
    val handle = database.value
    if (code != SQLITE_OK || handle == null) {
        if (handle != null) sqliteLibrary.close(handle)
        throw DatabaseUnavailable()
    }
    sqliteLibrary.busyTimeout(handle, 5_000)
    sqliteLibrary.extendedResultCodes(handle, 1)
    handle
}

private fun COpaquePointer.code(): Int = sqliteLibrary.extendedErrcode(this)

/** 一条独占 SQLite 连接；连接池保证同一时刻只有一个协程使用它。 */
private class SqliteConnection(path: String, foreignKeys: Boolean) : SqlConnection, SavepointConnection {
    private var handle: COpaquePointer? = openSqlite(path)

    init {
        if (foreignKeys) {
            try {
                control("PRAGMA foreign_keys = ON")
                check(query("PRAGMA foreign_keys", emptyList()).single().single() == "1") {
                    "SQLite foreign key enforcement unavailable"
                }
            } catch (failure: Throwable) {
                close()
                throw failure
            }
        }
    }

    private fun database(): COpaquePointer = handle ?: error("SQLite connection is closed")

    override fun prepareForReuse(): Boolean {
        val current = handle ?: return false
        return sqliteLibrary.autocommit(current) != 0
    }

    override fun begin(): Unit = begin(Isolation.DEFAULT)

    override fun begin(isolation: Isolation) {
        require(isolation == Isolation.DEFAULT || isolation == Isolation.SERIALIZABLE) {
            "SQLite transactions are serializable only"
        }
        // SQLite has no advisory lock: an immediate write transaction is the migration/write lock.
        control("BEGIN IMMEDIATE")
    }

    override fun savepoint(depth: Int) = control("SAVEPOINT kotandem_$depth")
    override fun rollbackTo(depth: Int) = control("ROLLBACK TO SAVEPOINT kotandem_$depth")
    override fun release(depth: Int) = control("RELEASE SAVEPOINT kotandem_$depth")

    override fun commit() = control("COMMIT")
    override fun rollback() = control("ROLLBACK")

    override fun query(sql: String, parameters: List<String?>): List<List<String?>> =
        fetch(sql, parameters).values

    override fun fetch(sql: String, parameters: List<String?>): SqlResult {
        require(sql.isNotBlank() && '\u0000' !in sql) { "Invalid SQLite statement" }
        return queryInternal(sql.replace(POSTGRES_NOW_MILLIS, SQLITE_NOW_MILLIS), parameters)
    }

    private fun control(sql: String) {
        queryInternal(sql, emptyList())
    }

    private fun queryInternal(sql: String, parameters: List<String?>): SqlResult = memScoped {
        val current = database()
        val statementVar = alloc<COpaquePointerVar>()
        val code = sqliteLibrary.prepare(current, sql.cstr.getPointer(this), -1, statementVar.ptr, null)
        val statement = statementVar.value
        if (code != SQLITE_OK || statement == null) throw sqliteFailure(sqliteLibrary.extendedErrcode(current))
        try {
            for ((index, parameter) in parameters.withIndex()) {
                val name = "\$${index + 1}".cstr.getPointer(this)
                val position = sqliteLibrary.bindParameterIndex(statement, name).let {
                    if (it == 0) index + 1 else it
                }
                require(position in 1..sqliteLibrary.bindParameterCount(statement)) { "Invalid SQLite parameter index" }
                val bound = if (parameter == null) {
                    sqliteLibrary.bindNull(statement, position)
                } else {
                    require('\u0000' !in parameter) { "NUL in SQLite parameter" }
                    sqliteLibrary.bindText(statement, position, parameter.cstr.getPointer(this), -1, null)
                }
                if (bound != SQLITE_OK) throw sqliteFailure(sqliteLibrary.extendedErrcode(current))
            }
            val count = sqliteLibrary.columnCount(statement)
            val columns = List(count) { index ->
                sqliteLibrary.columnName(statement, index)?.toKString() ?: ""
            }
            val rows = mutableListOf<List<String?>>()
            while (true) {
                val result = sqliteLibrary.step(statement)
                when (result) {
                    SQLITE_ROW -> rows += List(count) { index ->
                        when (sqliteLibrary.columnType(statement, index)) {
                            SQLITE_NULL -> null
                            else -> sqliteLibrary.columnText(statement, index)?.toKString() ?: ""
                        }
                    }
                    SQLITE_DONE -> break
                    else -> throw sqliteFailure(sqliteLibrary.extendedErrcode(current))
                }
            }
            SqlResult(columns, rows)
        } finally {
            sqliteLibrary.finalize(statement)
        }
    }

    override fun close() {
        val current = handle ?: return
        handle = null
        sqliteLibrary.close(current)
    }
}

/**
 * 创建惰性 SQLite 连接池，调用方负责关闭。`path` 可以是文件路径或 `:memory:`；
 * 内存数据库只在一个连接内有效，因此应保持容量为 1。SQLite 事务使用串行化语义。
 */
fun sqlite(
    path: String,
    capacity: Int = 1,
    acquireTimeoutMillis: Long = 5_000,
    idleTimeoutMillis: Long = 600_000,
    maxLifetimeMillis: Long = 1_800_000,
    transactionTimeoutMillis: Long = 0,
    telemetry: SqlTelemetry? = null,
): Database = sqlite(
    path, capacity, acquireTimeoutMillis, idleTimeoutMillis, maxLifetimeMillis, transactionTimeoutMillis,
    telemetry, foreignKeys = false,
)

/** 在每个物理连接第一次事务前配置外键强制检查，并验证驱动实际启用该能力。 */
fun sqlite(
    path: String,
    capacity: Int = 1,
    acquireTimeoutMillis: Long = 5_000,
    idleTimeoutMillis: Long = 600_000,
    maxLifetimeMillis: Long = 1_800_000,
    transactionTimeoutMillis: Long = 0,
    telemetry: SqlTelemetry? = null,
    foreignKeys: Boolean,
): Database {
    require(capacity > 0) { "Invalid SQLite pool capacity" }
    val databasePath = sqlitePath(path)
    return ConnectionPool(
        capacity,
        Dispatchers.IO,
        acquireTimeoutMillis,
        idleTimeoutMillis,
        maxLifetimeMillis,
        transactionTimeoutMillis = transactionTimeoutMillis,
        telemetry = telemetry,
        dialect = SqliteDialect,
    ) { SqliteConnection(databasePath, foreignKeys) }
}
