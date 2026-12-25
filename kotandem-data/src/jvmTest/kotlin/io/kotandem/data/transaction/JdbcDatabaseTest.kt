package io.kotandem.data.transaction

import io.kotandem.data.dialect.PostgresDialect
import io.kotandem.data.error.ConstraintKind
import io.kotandem.data.error.ConstraintViolation
import io.kotandem.data.error.DatabaseUnavailable
import io.kotandem.data.error.DeadlockDetected
import io.kotandem.data.error.SerializationFailure
import io.kotandem.data.statement.SqlParameter
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.ResultSetMetaData
import java.sql.SQLException
import java.sql.Statement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlinx.coroutines.test.runTest

/**
 * Project Name: KoTandem
 * Class Name: JdbcDatabaseTest
 * Description: 验证 JVM 开发态 JDBC 桥接的占位符改写、事务提交回滚、保存点与 SQLSTATE 错误分类。
 */
class JdbcDatabaseTest {
    @Test
    fun translatesPostgresDollarPlaceholdersIgnoringQuotedLiterals() {
        val params = listOf(SqlParameter.text("a"), SqlParameter.long(42L))
        val (sql, ordered) = translateDollarPlaceholders(
            "SELECT * FROM items WHERE tag = '\$1' AND id = \$2 AND name = \$1 AND alt = \$2",
            params,
        )
        assertEquals("SELECT * FROM items WHERE tag = '\$1' AND id = ? AND name = ? AND alt = ?", sql)
        assertEquals(listOf("42", "a", "42"), ordered.map { it.encoded })
    }

    @Test
    fun mapsStandardSqlStatesAndVendorCodesWithoutLeakingDetails() {
        assertEquals(ConstraintKind.UNIQUE, assertIs<ConstraintViolation>(mapJdbcFailure(SQLException("dup", "23505"))).kind)
        assertEquals(ConstraintKind.FOREIGN_KEY, assertIs<ConstraintViolation>(mapJdbcFailure(SQLException("fk", "23503"))).kind)
        assertEquals(ConstraintKind.NOT_NULL, assertIs<ConstraintViolation>(mapJdbcFailure(SQLException("nn", "23502"))).kind)
        assertEquals(ConstraintKind.CHECK, assertIs<ConstraintViolation>(mapJdbcFailure(SQLException("ck", "23514"))).kind)
        assertIs<DeadlockDetected>(mapJdbcFailure(SQLException("deadlock", "40P01")))
        assertIs<SerializationFailure>(mapJdbcFailure(SQLException("serial", "40001")))
        assertIs<DatabaseUnavailable>(mapJdbcFailure(SQLException("lost", "08006")))
    }

    @Test
    fun producesActionableDriverHintWithoutLeakingUrlCredentials() {
        val pgHint = missingJdbcDriverHint("jdbc:postgresql://secret-host:5432/prod?password=supersecret")
        assertEquals(
            "No JDBC driver found for PostgreSQL. Add implementation(\"org.postgresql:postgresql:<version>\") to server jvmMain dependencies for JVM dev mode.",
            pgHint,
        )
        assertEquals(
            "No JDBC driver found for SQLite. Add implementation(\"org.xerial:sqlite-jdbc:<version>\") to server jvmMain dependencies for JVM dev mode.",
            missingJdbcDriverHint("jdbc:sqlite:/tmp/app.db"),
        )
        assertEquals(
            "No JDBC driver found for MySQL. Add implementation(\"com.mysql:mysql-connector-j:<version>\") to server jvmMain dependencies for JVM dev mode.",
            missingJdbcDriverHint("jdbc:mysql://127.0.0.1:3306/app"),
        )
    }

    @Test
    fun executesTypedQueriesSavepointsCommitAndRollbackThroughConnectionPool() = runTest {
        val log = mutableListOf<String>()
        val db = jdbcDatabase(
            url = "jdbc:mock://local",
            dialect = PostgresDialect,
            capacity = 1,
            connect = { mockJdbcConnection(log) },
        )
        try {
            val value = db.transaction(isolation = Isolation.SERIALIZABLE) {
                val row = fetch("SELECT id, name FROM items WHERE id = \$1", SqlParameter.long(7L))
                runCatching {
                    db.transaction(Propagation.NESTED) {
                        execute("UPDATE items SET name = \$1 WHERE id = \$2", SqlParameter.text("bad"), SqlParameter.long(7L))
                        throw IllegalArgumentException("nested rollback")
                    }
                }
                row.one(listOf("id", "name")) { text("id") + ":" + text("name") }
            }
            assertEquals("7:Ada", value)
            assertFailsWith<IllegalStateException> {
                db.transaction { throw IllegalStateException("outer rollback") }
            }
        } finally {
            db.close()
        }
        assertEquals(
            listOf(
                "isolation=8",
                "autoCommit=false",
                "prepare:SELECT id, name FROM items WHERE id = ?",
                "bind:1=7L",
                "stmt:SAVEPOINT kotandem_1",
                "prepare:UPDATE items SET name = ? WHERE id = ?",
                "bind:1=bad",
                "bind:2=7L",
                "stmt:ROLLBACK TO SAVEPOINT kotandem_1",
                "stmt:RELEASE SAVEPOINT kotandem_1",
                "commit",
                "autoCommit=false",
                "rollback",
                "close",
            ),
            log,
        )
    }

    private fun mockJdbcConnection(log: MutableList<String>): Connection {
        var closed = false
        val loader = JdbcDatabaseTest::class.java.classLoader
        val meta = Proxy.newProxyInstance(loader, arrayOf(ResultSetMetaData::class.java)) { _, method, args ->
            when (method.name) {
                "getColumnCount" -> 2
                "getColumnLabel" -> if (args[0] == 1) "id" else "name"
                else -> null
            }
        } as ResultSetMetaData
        fun newResultSet(): ResultSet {
            var index = 0
            return Proxy.newProxyInstance(loader, arrayOf(ResultSet::class.java)) { _, method, args ->
                when (method.name) {
                    "getMetaData" -> meta
                    "next" -> (index++ == 0)
                    "getObject" -> if (args[0] == 1) 7L else "Ada"
                    "close" -> Unit
                    else -> null
                }
            } as ResultSet
        }
        fun newPreparedStatement(): PreparedStatement =
            Proxy.newProxyInstance(loader, arrayOf(PreparedStatement::class.java)) { _, method, args ->
                when (method.name) {
                    "setString" -> { log.add("bind:${args[0]}=${args[1]}"); Unit }
                    "setLong" -> { log.add("bind:${args[0]}=${args[1]}L"); Unit }
                    "setInt" -> { log.add("bind:${args[0]}=${args[1]}"); Unit }
                    "setBoolean" -> { log.add("bind:${args[0]}=${args[1]}"); Unit }
                    "setNull" -> { log.add("bind:${args[0]}=null"); Unit }
                    "execute" -> true
                    "executeUpdate" -> 1
                    "getResultSet" -> newResultSet()
                    "close" -> Unit
                    else -> null
                }
            } as PreparedStatement
        val statement = Proxy.newProxyInstance(loader, arrayOf(Statement::class.java)) { _, method, args ->
            when (method.name) {
                "execute" -> { log.add("stmt:${args[0]}"); false }
                "close" -> Unit
                else -> null
            }
        } as Statement
        return Proxy.newProxyInstance(loader, arrayOf(Connection::class.java)) { _, method, args ->
            when (method.name) {
                "isClosed" -> closed
                "setTransactionIsolation" -> { log.add("isolation=${args[0]}"); Unit }
                "setAutoCommit" -> { log.add("autoCommit=${args[0]}"); Unit }
                "prepareStatement" -> { log.add("prepare:${args[0]}"); newPreparedStatement() }
                "createStatement" -> statement
                "commit" -> { log.add("commit"); Unit }
                "rollback" -> { log.add("rollback"); Unit }
                "close" -> { closed = true; log.add("close"); Unit }
                else -> null
            }
        } as Connection
    }
}
