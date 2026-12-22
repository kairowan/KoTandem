@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.experimental.ExperimentalNativeApi::class)

package io.kotandem.data.mysql.connection

import io.kotandem.data.dialect.MySqlDialect
import io.kotandem.data.error.ConstraintKind
import io.kotandem.data.error.ConstraintViolation
import io.kotandem.data.error.DeadlockDetected
import io.kotandem.data.error.DatabaseUnavailable
import io.kotandem.data.error.SerializationFailure
import io.kotandem.data.pool.ConnectionPool
import io.kotandem.data.statement.SqlParameter
import io.kotandem.data.statement.SqlParameterType
import io.kotandem.data.statement.SqlResult
import io.kotandem.data.statement.SqlTelemetry
import io.kotandem.data.transaction.Database
import io.kotandem.data.transaction.Isolation
import io.kotandem.data.transaction.SavepointConnection
import io.kotandem.data.transaction.TypedSqlConnection
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.COpaquePointerVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.cstr
import kotlinx.cinterop.get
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

private const val MYSQL_DEADLOCK = 1213
private const val MYSQL_LOCK_WAIT_TIMEOUT = 1205
private const val MYSQL_UNIQUE = 1062
private const val MYSQL_FOREIGN_KEY = 1451
private const val MYSQL_FOREIGN_KEY_CHILD = 1452
private const val MYSQL_NOT_NULL = 1048
private const val MYSQL_CHECK = 3819

/** 按 libmysqlclient/libmariadb 的 C ABI 动态加载连接所需符号，不依赖 JVM 或 JDBC。 */
private class MysqlLibrary {
    private val handle = run {
        val path = getenv("KOTANDEM_MYSQL")?.toKString()
        require(path == null || path.startsWith('/')) { "KOTANDEM_MYSQL must be an absolute path" }
        val candidates = if (path != null) {
            listOf(path)
        } else when (Platform.osFamily) {
            kotlin.native.OsFamily.MACOSX -> listOf(
                "/opt/homebrew/opt/mariadb-connector-c/lib/libmariadb.dylib",
                "/opt/homebrew/opt/mysql-client/lib/libmysqlclient.dylib",
            )
            else -> listOf("libmariadb.so.3", "libmysqlclient.so.21", "libmysqlclient.so")
        }
        candidates.firstNotNullOfOrNull { dlopen(it, RTLD_NOW or RTLD_LOCAL) }
            ?: error("Cannot load a MySQL client library")
    }

    private fun symbol(name: String): COpaquePointer = dlsym(handle, name) ?: error("Missing MySQL symbol: $name")

    val init = symbol("mysql_init").reinterpret<CFunction<(COpaquePointer?) -> COpaquePointer?>>()
    val realConnect = symbol("mysql_real_connect").reinterpret<CFunction<(
        COpaquePointer?, CString?, CString?, CString?, CString?, Int, CString?, Long,
    ) -> COpaquePointer?>>()
    val close = symbol("mysql_close").reinterpret<CFunction<(COpaquePointer?) -> Unit>>()
    val setCharacterSet = symbol("mysql_set_character_set")
        .reinterpret<CFunction<(COpaquePointer?, CString?) -> Int>>()
    val realQuery = symbol("mysql_real_query")
        .reinterpret<CFunction<(COpaquePointer?, CString?, Long) -> Int>>()
    val storeResult = symbol("mysql_store_result").reinterpret<CFunction<(COpaquePointer?) -> COpaquePointer?>>()
    val freeResult = symbol("mysql_free_result").reinterpret<CFunction<(COpaquePointer?) -> Unit>>()
    val affectedRows = symbol("mysql_affected_rows").reinterpret<CFunction<(COpaquePointer?) -> ULong>>()
    val fieldCount = symbol("mysql_field_count").reinterpret<CFunction<(COpaquePointer?) -> Int>>()
    val numFields = symbol("mysql_num_fields").reinterpret<CFunction<(COpaquePointer?) -> Int>>()
    val fetchRow = symbol("mysql_fetch_row")
        .reinterpret<CFunction<(COpaquePointer?) -> CPointer<CPointerVar<ByteVar>>?>>()
    val fetchFieldDirect = symbol("mysql_fetch_field_direct")
        .reinterpret<CFunction<(COpaquePointer?, Int) -> COpaquePointer?>>()
    val errno = symbol("mysql_errno").reinterpret<CFunction<(COpaquePointer?) -> Int>>()
    val escapeString = symbol("mysql_real_escape_string").reinterpret<CFunction<(
        COpaquePointer?, CString?, CString?, Long,
    ) -> Long>>()
}

private val mysqlLibrary by lazy { MysqlLibrary() }

private fun mysqlFailure(code: Int): Throwable = when (code) {
    MYSQL_UNIQUE -> ConstraintViolation(ConstraintKind.UNIQUE)
    MYSQL_FOREIGN_KEY, MYSQL_FOREIGN_KEY_CHILD -> ConstraintViolation(ConstraintKind.FOREIGN_KEY)
    MYSQL_NOT_NULL -> ConstraintViolation(ConstraintKind.NOT_NULL)
    MYSQL_CHECK -> ConstraintViolation(ConstraintKind.CHECK)
    MYSQL_DEADLOCK -> DeadlockDetected()
    MYSQL_LOCK_WAIT_TIMEOUT -> SerializationFailure()
    2002, 2003, 2005, 2006, 2013, 2055 -> DatabaseUnavailable()
    else -> IllegalStateException("MySQL operation failed ($code)")
}

private fun requireSqlText(value: String, name: String): String {
    require(value.isNotBlank() && '\u0000' !in value) { "Invalid MySQL $name" }
    return value
}

private fun openMysql(host: String, port: Int, database: String, username: String, password: String): COpaquePointer {
    require(host.isNotBlank() && '\u0000' !in host && '\u0000' !in database) { "Invalid MySQL endpoint" }
    require(username.isNotEmpty() && '\u0000' !in username && '\u0000' !in password) { "Invalid MySQL credential" }
    require(port in 1..65535) { "Invalid MySQL port" }
    val connection = memScoped {
        val handle = mysqlLibrary.init(null) ?: throw DatabaseUnavailable()
        val connected = mysqlLibrary.realConnect(
            handle,
            host.cstr.getPointer(this),
            username.cstr.getPointer(this),
            password.cstr.getPointer(this),
            database.cstr.getPointer(this),
            port,
            null,
            2L,
        )
        if (connected == null) {
            val code = mysqlLibrary.errno(handle)
            mysqlLibrary.close(handle)
            throw mysqlFailure(code)
        }
        mysqlLibrary.setCharacterSet(handle, "utf8mb4".cstr.getPointer(this))
        handle
    }
    simpleQuery(connection, "SET SESSION sql_mode = CONCAT_WS(',', NULLIF(@@sql_mode, ''), 'ANSI_QUOTES')")
    return connection
}

private fun simpleQuery(connection: COpaquePointer, sql: String): SqlResult = memScoped {
    val text = requireSqlText(sql, "SQL")
    val bytes = text.encodeToByteArray()
    if (mysqlLibrary.realQuery(connection, text.cstr.getPointer(this), bytes.size.toLong()) != 0) {
        throw mysqlFailure(mysqlLibrary.errno(connection))
    }
    if (mysqlLibrary.fieldCount(connection) == 0) return@memScoped SqlResult(emptyList(), emptyList())
    val result = mysqlLibrary.storeResult(connection) ?: throw mysqlFailure(mysqlLibrary.errno(connection))
    try {
        val count = mysqlLibrary.numFields(result)
        val columns = List(count) { index ->
            val field = mysqlLibrary.fetchFieldDirect(result, index)
                ?: throw IllegalStateException("Missing MySQL field metadata")
            field.reinterpret<CPointerVar<ByteVar>>()[0]?.toKString() ?: ""
        }
        val rows = mutableListOf<List<String?>>()
        while (true) {
            val row = mysqlLibrary.fetchRow(result) ?: break
            rows.add(List(count) { index -> row[index]?.toKString() })
        }
        SqlResult(columns, rows)
    } finally {
        mysqlLibrary.freeResult(result)
    }
}

private fun isWordChar(value: Char): Boolean = value.isLetterOrDigit() || value == '_'

/** 在字符串引用之外查找 SQL 关键字，避免把值或标识符里的文字当作分句符。 */
internal fun findKeyword(sql: String, keyword: String, start: Int = 0): Int {
    var quote: Char? = null
    var index = start
    while (index < sql.length) {
        val current = sql[index]
        if (quote != null) {
            if (current == '\\' && quote != '`' && index + 1 < sql.length) {
                index += 2
                continue
            }
            if (current == quote) {
                if (index + 1 < sql.length && sql[index + 1] == quote) {
                    index += 2
                    continue
                }
                quote = null
            }
            index += 1
            continue
        }
        if (current == '\'' || current == '"' || current == '`') {
            quote = current
            index += 1
            continue
        }
        if (sql.regionMatches(index, keyword, 0, keyword.length, ignoreCase = true) &&
            (index == 0 || !isWordChar(sql[index - 1])) &&
            (index + keyword.length == sql.length || !isWordChar(sql[index + keyword.length]))
        ) return index
        index += 1
    }
    return -1
}

private fun splitTopLevel(text: String, separator: Char): List<String> {
    val result = mutableListOf<String>()
    var start = 0
    var depth = 0
    var quote: Char? = null
    var index = 0
    while (index < text.length) {
        val current = text[index]
        if (quote != null) {
            if (current == '\\' && quote != '`') {
                index += 2
                continue
            }
            if (current == quote) {
                if (index + 1 < text.length && text[index + 1] == quote) {
                    index += 2
                    continue
                }
                quote = null
            }
            index += 1
            continue
        }
        when (current) {
            '\'', '"', '`' -> quote = current
            '(' -> depth += 1
            ')' -> depth -= 1
            separator -> if (depth == 0) {
                result.add(text.substring(start, index).trim())
                start = index + 1
            }
        }
        index += 1
    }
    result.add(text.substring(start).trim())
    return result
}

private fun splitTopLevelKeyword(text: String, keyword: String): List<String> {
    val result = mutableListOf<String>()
    var start = 0
    var depth = 0
    var quote: Char? = null
    var index = 0
    while (index < text.length) {
        val current = text[index]
        if (quote != null) {
            if (current == '\\' && quote != '`') {
                index += 2
                continue
            }
            if (current == quote) {
                if (index + 1 < text.length && text[index + 1] == quote) {
                    index += 2
                    continue
                }
                quote = null
            }
            index += 1
            continue
        }
        when (current) {
            '\'', '"', '`' -> quote = current
            '(' -> depth += 1
            ')' -> depth -= 1
            else -> if (depth == 0 && text.regionMatches(index, keyword, 0, keyword.length, ignoreCase = true) &&
                (index == 0 || !isWordChar(text[index - 1])) &&
                (index + keyword.length == text.length || !isWordChar(text[index + keyword.length]))
            ) {
                result.add(text.substring(start, index).trim())
                start = index + keyword.length
                index = start
                continue
            }
        }
        index += 1
    }
    result.add(text.substring(start).trim())
    return result
}

private fun unquotedColumn(expression: String): String {
    var value = expression.trim()
    while (value.length >= 2 && ((value.first() == '"' && value.last() == '"') ||
            (value.first() == '`' && value.last() == '`'))
    ) {
        value = value.substring(1, value.length - 1)
    }
    return value.substringAfterLast('.')
}

private fun referencesColumn(condition: String, column: String): Boolean {
    val escaped = Regex.escape(column)
    return Regex("(?i)(?<![A-Za-z0-9_])[\\\"`]?$escaped[\\\"`]?(?![A-Za-z0-9_])")
        .containsMatchIn(condition)
}

private fun closingParen(sql: String, opening: Int): Int {
    var depth = 0
    var quote: Char? = null
    var index = opening
    while (index < sql.length) {
        val current = sql[index]
        if (quote != null) {
            if (current == '\\' && quote != '`') {
                index += 2
                continue
            }
            if (current == quote) {
                if (index + 1 < sql.length && sql[index + 1] == quote) {
                    index += 2
                    continue
                }
                quote = null
            }
            index += 1
            continue
        }
        when (current) {
            '\'', '"', '`' -> quote = current
            '(' -> depth += 1
            ')' -> {
                depth -= 1
                if (depth == 0) return index
            }
        }
        index += 1
    }
    error("Unbalanced MySQL SQL parentheses")
}

internal fun countInsertRows(sql: String): Int {
    val boundary = listOf(findKeyword(sql, "ON DUPLICATE KEY UPDATE"), findKeyword(sql, "ON CONFLICT"))
        .filter { it >= 0 }.minOrNull()
    val insert = if (boundary == null) sql else sql.substring(0, boundary)
    val values = findKeyword(insert, "VALUES")
    if (values < 0) return 1
    var index = values
    var depth = 0
    var rows = 0
    var quote: Char? = null
    while (index < insert.length) {
        val current = insert[index]
        if (quote != null) {
            if (current == '\\' && quote != '`') {
                index += 2
                continue
            }
            if (current == quote) {
                if (index + 1 < insert.length && insert[index + 1] == quote) {
                    index += 2
                    continue
                }
                quote = null
            }
            index += 1
            continue
        }
        when (current) {
            '\'', '"', '`' -> quote = current
            '(' -> {
                if (depth == 0) rows += 1
                depth += 1
            }
            ')' -> depth -= 1
        }
        index += 1
    }
    return maxOf(1, rows)
}

internal fun translateUpsert(sql: String): String {
    val conflict = findKeyword(sql, "ON CONFLICT")
    if (conflict < 0) return sql
    val update = findKeyword(sql, "DO UPDATE SET", conflict)
    require(update >= 0) { "MySQL adapter requires ON DUPLICATE KEY UPDATE semantics" }
    var assignments = sql.substring(update + "DO UPDATE SET".length).trim()
    var where: String? = null
    val whereIndex = findKeyword(assignments, "WHERE")
    if (whereIndex >= 0) {
        where = assignments.substring(whereIndex + "WHERE".length).trim()
        assignments = assignments.substring(0, whereIndex).trim()
    }
    val transformed = splitTopLevel(assignments, ',').joinToString(", ") { assignment ->
        val equals = assignment.indexOf('=')
        require(equals > 0) { "Invalid MySQL upsert assignment" }
        val left = assignment.substring(0, equals).trim()
        val right = assignment.substring(equals + 1).trim()
        val value = if (right.startsWith("EXCLUDED.", ignoreCase = true)) {
            "VALUES(${right.substring("EXCLUDED.".length).trim()})"
        } else {
            right
        }
        if (where == null) "$left = $value" else "$left = IF($where, $value, $left)"
    }
    return sql.substring(0, conflict).trimEnd() + " ON DUPLICATE KEY UPDATE " + transformed
}

/** 翻译前保存的 upsert 冲突列与更新保护条件，供影响行数回读使用。 */
private class UpsertContext(val conflictColumns: List<String>, val activeCondition: String?)

private fun upsertContext(sql: String): UpsertContext? {
    val conflict = findKeyword(sql, "ON CONFLICT")
    if (conflict < 0) return null
    val opening = sql.indexOf('(', conflict)
    require(opening > conflict) { "Cannot parse MySQL ON CONFLICT columns" }
    val closing = closingParen(sql, opening)
    val columns = splitTopLevel(sql.substring(opening + 1, closing), ',')
    val update = findKeyword(sql, "DO UPDATE SET", conflict)
    require(update >= 0) { "MySQL upsert requires DO UPDATE SET" }
    val where = findKeyword(sql, "WHERE", update)
    return UpsertContext(columns, if (where >= 0) sql.substring(where + "WHERE".length).trim() else null)
}

private fun insertColumns(sql: String): List<String> {
    val into = findKeyword(sql, "INTO")
    val opening = sql.indexOf('(', into)
    require(into >= 0 && opening > into) { "Cannot parse MySQL INSERT columns" }
    val closing = closingParen(sql, opening)
    return splitTopLevel(sql.substring(opening + 1, closing), ',')
}

private fun insertTuples(sql: String): List<List<String>> {
    val values = findKeyword(sql, "VALUES")
    require(values >= 0) { "Cannot parse MySQL INSERT values" }
    val tuples = mutableListOf<List<String>>()
    var index = values + "VALUES".length
    while (index < sql.length) {
        while (index < sql.length && (sql[index].isWhitespace() || sql[index] == ',')) index += 1
        if (index >= sql.length || sql[index] != '(') break
        val closing = closingParen(sql, index)
        tuples.add(splitTopLevel(sql.substring(index + 1, closing), ','))
        index = closing + 1
    }
    require(tuples.isNotEmpty()) { "Cannot parse MySQL INSERT tuples" }
    return tuples
}

private fun countUpsertMatches(connection: COpaquePointer, sql: String, context: UpsertContext): Int {
    val into = findKeyword(sql, "INTO")
    val opening = sql.indexOf('(', into)
    require(into >= 0 && opening > into) { "Cannot parse MySQL upsert table" }
    val table = sql.substring(into + "INTO".length, opening).trim()
    val columns = insertColumns(sql)
    val tuples = insertTuples(sql)
    val positions = context.conflictColumns.map { conflict ->
        columns.indexOfFirst { unquotedColumn(it) == unquotedColumn(conflict) }
            .takeIf { it >= 0 }
            ?: throw IllegalArgumentException("MySQL upsert conflict column missing from insert")
    }
    val predicates = tuples.map { tuple ->
        positions.joinToString(" AND ") { position -> "${columns[position]} <=> ${tuple[position]}" }
    }
    val active = context.activeCondition?.let { " AND ($it)" }.orEmpty()
    val result = simpleQuery(
        connection,
        "SELECT COUNT(*) AS count FROM $table WHERE (${predicates.joinToString(" OR ")})$active",
    )
    return result.one { long("count") }.toInt()
}

private fun escapeLiteral(connection: COpaquePointer, value: String): String = memScoped {
    val bytes = value.encodeToByteArray()
    val buffer = allocArray<ByteVar>(bytes.size * 2 + 1)
    val length = mysqlLibrary.escapeString(
        connection,
        buffer,
        value.cstr.getPointer(this),
        bytes.size.toLong(),
    )
    require(length >= 0L) { "Cannot escape MySQL parameter" }
    "'" + buffer.reinterpret<ByteVar>().toKString() + "'"
}

private fun renderSql(connection: COpaquePointer, sql: String, parameters: List<SqlParameter>): String {
    val output = StringBuilder(sql.length + parameters.size * 8)
    var quote: Char? = null
    var index = 0
    var next = 0
    while (index < sql.length) {
        val current = sql[index]
        if (quote != null) {
            output.append(current)
            if (current == '\\' && quote != '`' && index + 1 < sql.length) {
                output.append(sql[index + 1])
                index += 2
                continue
            }
            if (current == quote) {
                if (index + 1 < sql.length && sql[index + 1] == quote) {
                    output.append(sql[index + 1])
                    index += 2
                    continue
                }
                quote = null
            }
            index += 1
            continue
        }
        if (current == '\'' || current == '"' || current == '`') {
            quote = current
            output.append(current)
            index += 1
            continue
        }
        if (current == '?') {
            require(next < parameters.size) { "Too many MySQL parameter markers" }
            output.append(renderParameter(connection, parameters[next++]))
            index += 1
            continue
        }
        if (current == '$' && index + 1 < sql.length && sql[index + 1] in '1'..'9') {
            var end = index + 1
            while (end < sql.length && sql[end] in '0'..'9') end += 1
            val position = sql.substring(index + 1, end).toIntOrNull()
                ?: throw IllegalArgumentException("Invalid MySQL parameter index")
            require(position in 1..parameters.size) { "Invalid MySQL parameter index" }
            output.append(renderParameter(connection, parameters[position - 1]))
            index = end
            continue
        }
        output.append(current)
        index += 1
    }
    return output.toString()
}

private fun renderParameter(connection: COpaquePointer, parameter: SqlParameter): String {
    val value = parameter.encoded
    return if (value == null) "NULL" else when (parameter.type) {
        SqlParameterType.TEXT -> escapeLiteral(connection, value)
        SqlParameterType.INT, SqlParameterType.LONG -> {
            val number = value.toLongOrNull() ?: throw IllegalArgumentException("Invalid numeric SQL parameter")
            number.toString()
        }
        SqlParameterType.BOOLEAN -> if (value == "true") "1" else "0"
    }
}

/** 一条独占 MySQL 连接；连接池保证同一时刻只有一个协程使用它。 */
private class MySqlConnection(
    private val host: String,
    private val port: Int,
    private val database: String,
    private val username: String,
    private val password: String,
) : TypedSqlConnection, SavepointConnection {
    private var handle: COpaquePointer? = openMysql(host, port, database, username, password)

    private fun connection(): COpaquePointer = handle ?: error("MySQL connection is closed")

    override fun prepareForReuse(): Boolean = handle != null

    override fun begin(): Unit = begin(Isolation.DEFAULT)

    override fun begin(isolation: Isolation): Unit {
        val level = when (isolation) {
            Isolation.DEFAULT -> null
            Isolation.READ_COMMITTED -> "READ COMMITTED"
            Isolation.REPEATABLE_READ -> "REPEATABLE READ"
            Isolation.SERIALIZABLE -> "SERIALIZABLE"
            else -> throw UnsupportedOperationException("Unsupported MySQL isolation")
        }
        if (level != null) simpleQuery(connection(), "SET TRANSACTION ISOLATION LEVEL $level")
        simpleQuery(connection(), "START TRANSACTION")
        Unit
    }

    override fun savepoint(depth: Int): Unit { simpleQuery(connection(), "SAVEPOINT kotandem_$depth") }
    override fun rollbackTo(depth: Int): Unit { simpleQuery(connection(), "ROLLBACK TO SAVEPOINT kotandem_$depth") }
    override fun release(depth: Int): Unit { simpleQuery(connection(), "RELEASE SAVEPOINT kotandem_$depth") }
    override fun commit(): Unit { simpleQuery(connection(), "COMMIT") }
    override fun rollback(): Unit { simpleQuery(connection(), "ROLLBACK") }

    override fun query(sql: String, parameters: List<String?>): List<List<String?>> =
        fetchTyped(sql, parameters.map { SqlParameter.text(it) }).values

    override fun fetch(sql: String, parameters: List<String?>): SqlResult =
        fetchTyped(sql, parameters.map { SqlParameter.text(it) })

    override fun queryTyped(sql: String, parameters: List<SqlParameter>): List<List<String?>> =
        fetchTyped(sql, parameters).values

    override fun executeTyped(sql: String, parameters: List<SqlParameter>): Int {
        val current = connection()
        val text = renderSql(current, requireSqlText(sql, "SQL"), parameters)
        require(findKeyword(text, "RETURNING") < 0) { "MySQL execute cannot return rows" }
        simpleQuery(current, translateUpsert(text))
        return mysqlLibrary.affectedRows(current).toInt()
    }

    override fun fetchTyped(sql: String, parameters: List<SqlParameter>): SqlResult {
        val current = connection()
        val text = renderSql(current, requireSqlText(sql, "SQL"), parameters)
        val returning = findKeyword(text, "RETURNING")
        if (returning < 0) return simpleQuery(current, translateUpsert(text))
        val base = text.substring(0, returning).trimEnd()
        val projection = text.substring(returning + "RETURNING".length).trim()
        val start = base.trimStart().take(6).uppercase()
        val operation = upsertContext(base)
        return when {
            start.startsWith("INSERT") -> insertReturning(current, translateUpsert(base), projection, operation)
            start.startsWith("UPDATE") -> updateReturning(current, base, projection)
            start.startsWith("DELETE") -> deleteReturning(current, base, projection)
            else -> throw UnsupportedOperationException("MySQL RETURNING emulation supports INSERT, UPDATE and DELETE")
        }
    }

    private fun insertReturning(
        connection: COpaquePointer,
        sql: String,
        projection: String,
        upsert: UpsertContext? = null,
    ): SqlResult {
        val countReturn = partition(projection)
        if (countReturn != null) {
            simpleQuery(connection, sql)
            val count = if (upsert == null) countInsertRows(sql) else countUpsertMatches(connection, sql, upsert)
            return SqlResult(listOf(countReturn), List(count) { listOf("1") })
        }
        val insert = findKeyword(sql, "INSERT")
        val into = findKeyword(sql, "INTO", insert)
        val opening = sql.indexOf('(', into)
        require(into >= 0 && opening > into) { "Cannot parse MySQL INSERT RETURNING" }
        val table = sql.substring(into + "INTO".length, opening).trim()
        val closing = closingParen(sql, opening)
        val columns = splitTopLevel(sql.substring(opening + 1, closing), ',')
        val values = findKeyword(sql, "VALUES")
        require(values > 0) { "Cannot parse MySQL INSERT RETURNING" }
        val tupleStart = sql.indexOf('(', values)
        require(tupleStart > values) { "Cannot parse MySQL INSERT RETURNING" }
        val tupleEnd = closingParen(sql, tupleStart)
        val first = splitTopLevel(sql.substring(tupleStart + 1, tupleEnd), ',').first()
        simpleQuery(connection, sql)
        return simpleQuery(connection, "SELECT $projection FROM $table WHERE ${columns.first()} = $first")
    }

    private fun updateReturning(connection: COpaquePointer, sql: String, projection: String): SqlResult {
        val update = findKeyword(sql, "UPDATE")
        val set = findKeyword(sql, "SET", update)
        require(update >= 0 && set > update) { "Cannot parse MySQL UPDATE RETURNING" }
        val table = sql.substring(update + "UPDATE".length, set).trim()
        val where = findKeyword(sql, "WHERE")
        require(where >= 0) { "MySQL UPDATE RETURNING requires a WHERE condition" }
        val setClause = sql.substring(set + "SET".length, where).trim()
        val changedColumns = splitTopLevel(setClause, ',').map { assignment ->
            unquotedColumn(assignment.substringBefore('='))
        }.filter { it.isNotBlank() }
        val conditions = splitTopLevelKeyword(
            sql.substring(where + "WHERE".length).trim(),
            "AND",
        )
        val stable = conditions.filter { condition ->
            changedColumns.none { column -> referencesColumn(condition, column) }
        }
        require(stable.isNotEmpty()) { "MySQL UPDATE RETURNING requires a stable WHERE condition" }
        val whereClause = " WHERE " + stable.joinToString(" AND ")
        simpleQuery(connection, sql)
        if (mysqlLibrary.affectedRows(connection) == 0UL) {
            return simpleQuery(connection, "SELECT $projection FROM $table WHERE 1 = 0")
        }
        return simpleQuery(connection, "SELECT $projection FROM $table$whereClause")
    }

    private fun deleteReturning(connection: COpaquePointer, sql: String, projection: String): SqlResult {
        val delete = findKeyword(sql, "DELETE")
        val from = findKeyword(sql, "FROM", delete)
        val where = findKeyword(sql, "WHERE")
        require(delete >= 0 && from > delete) { "Cannot parse MySQL DELETE RETURNING" }
        val table = sql.substring(from + "FROM".length, if (where >= 0) where else sql.length).trim()
        val whereClause = if (where >= 0) " " + sql.substring(where) else ""
        val selected = simpleQuery(connection, "SELECT $projection FROM $table$whereClause")
        simpleQuery(connection, sql)
        return selected
    }

    private fun partition(projection: String): String? {
        val trimmed = projection.trim()
        if (!trimmed.startsWith("1 ") && trimmed != "1") return null
        return trimmed.substringAfter(" AS ", "inserted").trim().trim('"', '`')
    }

    override fun close() {
        val current = handle ?: return
        handle = null
        mysqlLibrary.close(current)
    }
}

/**
 * 创建惰性 MySQL 连接池，调用方负责关闭。驱动通过 `KOTANDEM_MYSQL` 指定可信的
 * libmysqlclient/libmariadb 路径；它使用客户端字面量绑定和 RESTRICT 级写入回读模拟。
 */
fun mysql(
    host: String,
    database: String,
    username: String,
    password: String = "",
    port: Int = 3306,
    capacity: Int = 4,
    acquireTimeoutMillis: Long = 5_000,
    idleTimeoutMillis: Long = 600_000,
    maxLifetimeMillis: Long = 1_800_000,
    transactionTimeoutMillis: Long = 0,
    telemetry: SqlTelemetry? = null,
): Database {
    require(capacity > 0) { "Invalid MySQL pool capacity" }
    return ConnectionPool(
        capacity,
        Dispatchers.IO,
        acquireTimeoutMillis,
        idleTimeoutMillis,
        maxLifetimeMillis,
        transactionTimeoutMillis = transactionTimeoutMillis,
        telemetry = telemetry,
        dialect = MySqlDialect,
    ) { MySqlConnection(host, port, database, username, password) }
}
