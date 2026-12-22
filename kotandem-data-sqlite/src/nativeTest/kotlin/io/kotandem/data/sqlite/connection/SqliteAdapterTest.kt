package io.kotandem.data.sqlite.connection

import io.kotandem.data.repository.Column
import io.kotandem.data.repository.ManagedColumns
import io.kotandem.data.repository.SqlTable
import io.kotandem.data.repository.repository
import io.kotandem.data.statement.SqlParameter
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Project Name: KoTandem
 * Class Name: SqliteAdapterTest
 * Description: 用内存 SQLite 验证原生连接池、参数绑定、RETURNING、回滚和托管时间字段。
 */
class SqliteAdapterTest {
    private val id = Column<String>("id", SqlParameter::text)
    private val name = Column<String>("name", SqlParameter::text)
    private val created = Column<Long>("created", SqlParameter::long)
    private val table = SqlTable<Pair<String, String>, String>(
        "items",
        id,
        listOf(id, name),
        setOf(name),
    ) { text("id") to text("name") }
    private val timed = SqlTable<Pair<String, String?>, String>(
        "timed",
        id,
        listOf(id, name, created),
        setOf(name),
        ManagedColumns(createdAt = created),
    ) { text("id") to textOrNull("name") }

    @Test
    fun crudUsesReturningAndParameterBinding(): Unit = runBlocking {
        val database = sqlite(":memory:")
        try {
            database.transaction { fetch("CREATE TABLE items (id TEXT PRIMARY KEY, name TEXT NOT NULL)") }
            database.transaction {
                assertEquals("1" to "Ada", repository(table).insert("1") { set(name, "Ada") })
                assertEquals("2" to "Lin", repository(table).insert("2") { set(name, "Lin") })
                assertEquals("1" to "Ada II", repository(table).updateById("1") { set(name, "Ada II") })
                assertEquals("1" to "Ada II", repository(table).findById("1"))
                assertEquals(2, repository(table).list(limit = 10).size)
                assertEquals("2" to "Lin", repository(table).deleteById("2"))
                assertNull(repository(table).findById("2"))
            }
            database.transaction {
                repository(table).insert("3") { set(name, "Temp") }
            }
            try {
                database.transaction {
                    repository(table).insert("4") { set(name, "Rolled back") }
                    error("rollback")
                }
            } catch (_: IllegalStateException) {
                // expected
            }
            database.transaction { assertNull(repository(table).findById("4")) }
            database.transaction { fetch("DROP TABLE items") }
            Unit
        } finally {
            database.close()
        }
    }

    @Test
    fun managedTimestampIsEvaluatedBySqlite(): Unit = runBlocking {
        val database = sqlite(":memory:")
        try {
            database.transaction {
                fetch(
                    "CREATE TABLE timed (id TEXT PRIMARY KEY, name TEXT NOT NULL, " +
                        "created INTEGER NOT NULL)",
                )
                val inserted = repository(timed).insert("1") { set(name, "Timed") }
                assertEquals("1" to "Timed", inserted)
                val stored = repository(timed).findById("1")
                assertEquals("1" to "Timed", stored)
            }
            database.transaction { fetch("DROP TABLE timed") }
            Unit
        } finally {
            database.close()
        }
    }
}
