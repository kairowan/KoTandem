package io.kotandem.data.transaction

import io.kotandem.data.dialect.PostgresDialect
import io.kotandem.data.dialect.SqlDialect
import io.kotandem.data.error.ConstraintKind
import io.kotandem.data.error.ConstraintViolation
import io.kotandem.data.error.DatabaseUnavailable
import io.kotandem.data.error.DeadlockDetected
import io.kotandem.data.error.SerializationFailure
import io.kotandem.data.pool.ConnectionPool
import io.kotandem.data.statement.SqlParameter
import io.kotandem.data.statement.SqlParameterType
import io.kotandem.data.statement.SqlResult
import io.kotandem.data.statement.SqlTelemetry
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.SQLException
import java.sql.Types
import kotlinx.coroutines.Dispatchers

/**
 * 在 JVM 开发态通过标准 JDBC 创建 KoTandem [Database] 连接池，支持 SQLite、PostgreSQL、MySQL 等驱动，
 * 让开发循环无需等待 Native 链接即可直连真实本地数据库；生产原生服务端保持零 JVM 依赖。
 */
fun jdbcDatabase(
    url: String,
    dialect: SqlDialect = PostgresDialect,
    username: String? = null,
    password: String? = null,
    capacity: Int = 4,
    acquireTimeoutMillis: Long = 5_000,
    idleTimeoutMillis: Long = 600_000,
    maxLifetimeMillis: Long = 1_800_000,
    transactionTimeoutMillis: Long = 0,
    telemetry: SqlTelemetry? = null,
    connect: (() -> Connection)? = null,
): Database {
    require(url.isNotBlank() && '\u0000' !in url) { "Invalid JDBC URL" }
    require(capacity > 0) { "Invalid pool capacity" }
    val factory: () -> Connection = connect ?: {
        try {
            if (username != null) DriverManager.getConnection(url, username, password.orEmpty())
            else DriverManager.getConnection(url)
        } catch (error: SQLException) {
            if (error.sqlState == "08001") throw IllegalStateException(missingJdbcDriverHint(url))
            throw mapJdbcFailure(error)
        }
    }
    return ConnectionPool(
        capacity = capacity,
        dispatcher = Dispatchers.IO,
        acquireTimeoutMillis = acquireTimeoutMillis,
        idleTimeoutMillis = idleTimeoutMillis,
        maxLifetimeMillis = maxLifetimeMillis,
        transactionTimeoutMillis = transactionTimeoutMillis,
        telemetry = telemetry,
        dialect = dialect,
    ) {
        JdbcSqlConnection(factory(), dialect)
    }
}

/**
 * Project Name: KoTandem
 * Class Name: JdbcSqlConnection
 * Description: 将单个独占 JDBC Connection 适配为 KoTandem 的类型化事务与保存点连接。
 */
private class JdbcSqlConnection(
    private val connection: Connection,
    private val dialect: SqlDialect,
) : TypedSqlConnection, SavepointConnection {
    override fun prepareForReuse(): Boolean = try {
        !connection.isClosed
    } catch (_: SQLException) {
        false
    }

    override fun begin() = begin(Isolation.DEFAULT)

    override fun begin(isolation: Isolation) {
        try {
            when (isolation) {
                Isolation.DEFAULT -> Unit
                Isolation.READ_COMMITTED -> connection.transactionIsolation = Connection.TRANSACTION_READ_COMMITTED
                Isolation.REPEATABLE_READ -> connection.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
                Isolation.SERIALIZABLE -> connection.transactionIsolation = Connection.TRANSACTION_SERIALIZABLE
            }
            connection.autoCommit = false
        } catch (error: SQLException) {
            throw mapJdbcFailure(error)
        }
    }

    override fun savepoint(depth: Int) {
        executeControl("SAVEPOINT kotandem_$depth")
    }

    override fun rollbackTo(depth: Int) {
        executeControl("ROLLBACK TO SAVEPOINT kotandem_$depth")
    }

    override fun release(depth: Int) {
        executeControl("RELEASE SAVEPOINT kotandem_$depth")
    }

    override fun query(sql: String, parameters: List<String?>): List<List<String?>> =
        fetch(sql, parameters).values

    override fun fetch(sql: String, parameters: List<String?>): SqlResult =
        fetchTyped(sql, parameters.map { SqlParameter.text(it) })

    override fun queryTyped(sql: String, parameters: List<SqlParameter>): List<List<String?>> =
        fetchTyped(sql, parameters).values

    override fun fetchTyped(sql: String, parameters: List<SqlParameter>): SqlResult {
        val (jdbcSql, ordered) = translatePlaceholders(sql, parameters)
        return try {
            connection.prepareStatement(jdbcSql).use { statement ->
                bindParameters(statement, ordered)
                val hasResultSet = statement.execute()
                if (!hasResultSet) return SqlResult(emptyList(), emptyList())
                statement.resultSet.use { resultSet ->
                    val meta = resultSet.metaData
                    val count = meta.columnCount
                    val columns = List(count) { index -> meta.getColumnLabel(index + 1) }
                    val rows = mutableListOf<List<String?>>()
                    while (resultSet.next()) {
                        rows.add(
                            List(count) { index ->
                                val raw = resultSet.getObject(index + 1)
                                when (raw) {
                                    null -> null
                                    is Boolean -> if (raw) "true" else "false"
                                    else -> raw.toString()
                                }
                            },
                        )
                    }
                    SqlResult(columns, rows)
                }
            }
        } catch (error: SQLException) {
            throw mapJdbcFailure(error)
        }
    }

    override fun executeTyped(sql: String, parameters: List<SqlParameter>): Int {
        val (jdbcSql, ordered) = translatePlaceholders(sql, parameters)
        return try {
            connection.prepareStatement(jdbcSql).use { statement ->
                bindParameters(statement, ordered)
                statement.executeUpdate()
            }
        } catch (error: SQLException) {
            throw mapJdbcFailure(error)
        }
    }

    override fun commit() {
        try {
            connection.commit()
        } catch (error: SQLException) {
            throw mapJdbcFailure(error)
        }
    }

    override fun rollback() {
        try {
            connection.rollback()
        } catch (error: SQLException) {
            throw mapJdbcFailure(error)
        }
    }

    override fun close() {
        try {
            connection.close()
        } catch (_: SQLException) {
            // 释放池连接时忽略重复关闭错误。
        }
    }

    private fun executeControl(sql: String) {
        try {
            connection.createStatement().use { statement -> statement.execute(sql) }
        } catch (error: SQLException) {
            throw mapJdbcFailure(error)
        }
    }

    private fun translatePlaceholders(
        sql: String,
        parameters: List<SqlParameter>,
    ): Pair<String, List<SqlParameter>> {
        if (dialect != PostgresDialect || '$' !in sql) return sql to parameters
        return translateDollarPlaceholders(sql, parameters)
    }
}

/** 将 PostgreSQL 风格的 `$n` 位置占位符安全改写为 JDBC `?`，忽略引号字面量内的 `$`。 */
internal fun translateDollarPlaceholders(
    sql: String,
    parameters: List<SqlParameter>,
): Pair<String, List<SqlParameter>> {
    val out = StringBuilder(sql.length)
    val ordered = mutableListOf<SqlParameter>()
    var quote: Char? = null
    var index = 0
    while (index < sql.length) {
        val ch = sql[index]
        if (quote != null) {
            out.append(ch)
            if (ch == quote) {
                if (index + 1 < sql.length && sql[index + 1] == quote) {
                    out.append(sql[index + 1])
                    index += 2
                    continue
                }
                quote = null
            }
            index++
            continue
        }
        if (ch == '\'' || ch == '"') {
            quote = ch
            out.append(ch)
            index++
            continue
        }
        if (ch == '$' && index + 1 < sql.length && sql[index + 1].isDigit()) {
            var end = index + 1
            while (end < sql.length && sql[end].isDigit()) end++
            val position = sql.substring(index + 1, end).toIntOrNull()
                ?: throw IllegalArgumentException("Invalid SQL placeholder")
            require(position in 1..parameters.size) { "SQL placeholder $$position out of range" }
            ordered.add(parameters[position - 1])
            out.append('?')
            index = end
            continue
        }
        out.append(ch)
        index++
    }
    return out.toString() to if (ordered.isEmpty()) parameters else ordered
}

private fun bindParameters(statement: PreparedStatement, parameters: List<SqlParameter>) {
    for ((index, param) in parameters.withIndex()) {
        val slot = index + 1
        val encoded = param.encoded
        if (encoded == null) {
            val sqlType = when (param.type) {
                SqlParameterType.TEXT -> Types.VARCHAR
                SqlParameterType.INT -> Types.INTEGER
                SqlParameterType.LONG -> Types.BIGINT
                SqlParameterType.BOOLEAN -> Types.BOOLEAN
            }
            statement.setNull(slot, sqlType)
            continue
        }
        when (param.type) {
            SqlParameterType.TEXT -> statement.setString(slot, encoded)
            SqlParameterType.INT -> statement.setInt(slot, encoded.toInt())
            SqlParameterType.LONG -> statement.setLong(slot, encoded.toLong())
            SqlParameterType.BOOLEAN -> statement.setBoolean(slot, encoded == "true" || encoded == "1")
        }
    }
}

/** 根据 JDBC 协议前缀返回不泄露凭据的驱动缺失提示，便于开发态快速补充 JVM 依赖。 */
internal fun missingJdbcDriverHint(url: String): String {
    val lowered = url.trim().lowercase()
    return when {
        lowered.startsWith("jdbc:sqlite:") ->
            "No JDBC driver found for SQLite. Add implementation(\"org.xerial:sqlite-jdbc:<version>\") to server jvmMain dependencies for JVM dev mode."
        lowered.startsWith("jdbc:postgresql:") ->
            "No JDBC driver found for PostgreSQL. Add implementation(\"org.postgresql:postgresql:<version>\") to server jvmMain dependencies for JVM dev mode."
        lowered.startsWith("jdbc:mysql:") ->
            "No JDBC driver found for MySQL. Add implementation(\"com.mysql:mysql-connector-j:<version>\") to server jvmMain dependencies for JVM dev mode."
        lowered.startsWith("jdbc:mariadb:") ->
            "No JDBC driver found for MariaDB. Add implementation(\"org.mariadb.jdbc:mariadb-java-client:<version>\") to server jvmMain dependencies for JVM dev mode."
        else ->
            "No JDBC driver found on the JVM classpath. Add the matching JDBC driver to server jvmMain dependencies for JVM dev mode."
    }
}

/** 按标准 SQLSTATE 与常见驱动错误码分类，不对外暴露原始数据库错误文本。 */
internal fun mapJdbcFailure(error: SQLException): Throwable {
    val state = error.sqlState.orEmpty()
    val code = error.errorCode
    return when {
        state == "23505" || code == 1062 -> ConstraintViolation(ConstraintKind.UNIQUE)
        state == "23503" || code == 1451 || code == 1452 -> ConstraintViolation(ConstraintKind.FOREIGN_KEY)
        state == "23502" || code == 1048 -> ConstraintViolation(ConstraintKind.NOT_NULL)
        state == "23514" || code == 3819 -> ConstraintViolation(ConstraintKind.CHECK)
        state == "40P01" || code == 1213 -> DeadlockDetected()
        state == "40001" || code == 1205 || code == 5 || code == 6 -> SerializationFailure()
        state.startsWith("08") -> DatabaseUnavailable()
        code == 19 -> ConstraintViolation(ConstraintKind.UNIQUE)
        else -> IllegalStateException("JDBC operation failed (state=${state.ifEmpty { "unknown" }})")
    }
}
