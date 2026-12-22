package io.kotandem.data.repository

import io.kotandem.data.dialect.MySqlDialect
import io.kotandem.data.dialect.SqliteDialect
import io.kotandem.data.statement.SqlParameter
import io.kotandem.data.statement.SqlResult
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * Project Name: KoTandem
 * Class Name: DialectRepositoryTest
 * Description: 验证共享仓储按 MySQL 与 SQLite 方言生成独立 SQL，并覆盖不返回行写入的结果回读路径。
 */
class DialectRepositoryTest {
    private val id = Column<Long>("id", SqlParameter::long)
    private val name = Column<String>("name", SqlParameter::text)
    private val updatedAt = Column<Long>("updated_at", SqlParameter::long)
    private val version = Column<Long>("version", SqlParameter::long)
    private val deleted = Column<Boolean>("deleted", SqlParameter::boolean)

    @Test
    fun mysqlInsertAndBatchUseNativeSyntaxAndReadBackRows() = runTest {
        val table = SqlTable("items", id, listOf(id, name, updatedAt), setOf(name), ManagedColumns(updatedAt = updatedAt)) {
            long("id") to text("name")
        }
        val session = RecordingSession(MySqlDialect)
        session.onFetch = { _, _ -> SqlResult(table.names, listOf(listOf("1", "Ada", "1000"))) }
        val repository = session.repository(table)
        assertEquals(1L to "Ada", repository.insert(1L) { set(name, "Ada") })

        val (insertSql, insertParameters) = session.calls[0]
        assertEquals(
            "INSERT INTO `items` (`id`, `name`, `updated_at`) VALUES (?, ?, " +
                "FLOOR(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3)) * 1000))",
            insertSql,
        )
        assertFalse("RETURNING" in insertSql)
        assertEquals(listOf("1", "Ada"), insertParameters)
        assertContains(session.calls[1].first, "SELECT `id`, `name`, `updated_at` FROM `items` WHERE `id` = ?")

        val batchSession = RecordingSession(MySqlDialect)
        batchSession.onExecute = { _, _ -> 2 }
        assertEquals(
            2,
            batchSession.repository(table).insertAll(
                listOf(2L to "Lin", 3L to "Kai"),
                key = { it.first },
            ) { set(name, it.second) },
        )
        val (batchSql, batchParameters) = batchSession.calls.single()
        assertTrue(batchSql.startsWith("INSERT INTO `items` (`id`, `name`, `updated_at`) VALUES (?, ?, "))
        assertFalse("RETURNING" in batchSql)
        assertEquals(listOf("2", "Lin", "3", "Kai"), batchParameters)
    }

    @Test
    fun mysqlUpsertUsesNativeConflictClauseAndCountsSurvivingRows() = runTest {
        val table = SqlTable(
            "notes",
            id,
            listOf(id, name, updatedAt, deleted),
            setOf(name),
            ManagedColumns(deleted = deleted, updatedAt = updatedAt),
        ) { long("id") to text("name") }
        val session = RecordingSession(MySqlDialect)
        session.onFetch = { sql, _ ->
            if (sql.startsWith("SELECT COUNT")) SqlResult(listOf("upserted"), listOf(listOf("2"))) else {
                SqlResult(emptyList(), emptyList())
            }
        }
        session.onExecute = { _, _ -> 3 }
        val count = session.repository(table).upsertAll(
            listOf(1L to "Ada", 2L to "Lin"),
            key = { it.first },
            conflictOn = listOf(id),
            update = setOf(name),
        ) { set(name, it.second) }
        assertEquals(2, count)
        val (insertSql, insertParameters) = session.calls[0]
        assertContains(insertSql, "INSERT INTO `notes` (`id`, `name`, `deleted`, `updated_at`) VALUES (?, ?, ")
        assertContains(
            insertSql,
            "ON DUPLICATE KEY UPDATE `name` = IF(`notes`.`deleted` = FALSE, VALUES(`name`), `name`)",
        )
        assertFalse("ON CONFLICT" in insertSql)
        assertFalse("RETURNING" in insertSql)
        assertEquals(listOf("1", "Ada", "2", "Lin"), insertParameters)
        val (countSql, countParameters) = session.calls[1]
        assertEquals(
            "SELECT COUNT(*) AS upserted FROM `notes` WHERE ((`id` = ?) OR (`id` = ?)) AND `deleted` = FALSE",
            countSql,
        )
        assertEquals(listOf("1", "2"), countParameters)
    }

    @Test
    fun mysqlVersionedUpdateUsesAffectedRowsAndReadsTheResult() = runTest {
        val table = SqlTable(
            "notes",
            id,
            listOf(id, name, version, deleted, updatedAt),
            setOf(name),
            ManagedColumns(version = version, deleted = deleted, updatedAt = updatedAt),
        ) { long("id") to text("name") }
        val session = RecordingSession(MySqlDialect)
        session.onFetch = { _, _ ->
            SqlResult(table.names, listOf(listOf("7", "After", "4", "0", "1000")))
        }
        session.onExecute = { _, _ -> 1 }
        assertEquals(7L to "After", session.repository(table).updateById(7L, 3L) { set(name, "After") })
        val (sql, parameters) = session.calls[0]
        assertEquals(
            "UPDATE `notes` SET `name` = ?, `version` = `version` + 1, " +
                "`updated_at` = FLOOR(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3)) * 1000) " +
                "WHERE `id` = ? AND `deleted` = FALSE AND `version` = ?",
            sql,
        )
        assertFalse("RETURNING" in sql)
        assertEquals(listOf("After", "7", "3"), parameters)
        assertContains(session.calls[1].first, "WHERE `id` = ? AND `deleted` = FALSE")
    }

    @Test
    fun mysqlDeleteLocksTheRowBeforeRemovingIt() = runTest {
        val table = SqlTable("notes", id, listOf(id, name), setOf(name)) { long("id") to text("name") }
        val session = RecordingSession(MySqlDialect)
        session.onFetch = { _, _ -> SqlResult(table.names, listOf(listOf("5", "Old"))) }
        session.onExecute = { _, _ -> 1 }
        assertEquals(5L to "Old", session.repository(table).deleteById(5L))
        val (lockSql, lockParameters) = session.calls[0]
        assertContains(lockSql, "SELECT `id`, `name` FROM `notes` WHERE `id` = ? FOR UPDATE")
        assertEquals(listOf("5"), lockParameters)
        assertEquals("DELETE FROM `notes` WHERE `id` = ?", session.calls[1].first)
        assertFalse("RETURNING" in session.calls[1].first)
    }

    @Test
    fun sqliteAndMysqlSelectsRenderTheirOwnQuotingAndPlaceholderOrder() = runTest {
        val table = SqlTable("notes", id, listOf(id, name), setOf(name)) { long("id") to text("name") }
        val sqlite = RecordingSession(SqliteDialect)
        sqlite.onFetch = { _, _ -> SqlResult(table.names, emptyList()) }
        sqlite.repository(table).list(limit = 10, offset = 2) {
            gt(id, 1L)
            orderBy(name)
        }
        assertEquals(
            "SELECT \"id\", \"name\" FROM \"notes\" WHERE \"id\" > ? ORDER BY \"name\" ASC, \"id\" LIMIT ? OFFSET ?",
            sqlite.calls.single().first,
        )
        assertEquals(listOf("1", "10", "2"), sqlite.calls.single().second)

        val mysql = RecordingSession(MySqlDialect)
        mysql.onFetch = { _, _ -> SqlResult(table.names, emptyList()) }
        mysql.repository(table).list(limit = 10, offset = 2) {
            gt(id, 1L)
            orderBy(name)
        }
        assertEquals(
            "SELECT `id`, `name` FROM `notes` WHERE `id` > ? ORDER BY `name` ASC, `id` LIMIT ? OFFSET ?",
            mysql.calls.single().first,
        )
        assertEquals(listOf("1", "10", "2"), mysql.calls.single().second)
    }

    @Test
    fun sqliteKeepsReturningAndOnConflictSyntax() = runTest {
        val table = SqlTable(
            "notes",
            id,
            listOf(id, name, updatedAt),
            setOf(name),
            ManagedColumns(updatedAt = updatedAt),
        ) { long("id") to text("name") }
        val session = RecordingSession(SqliteDialect)
        session.onFetch = { _, _ -> SqlResult(listOf("upserted"), listOf(listOf("1"))) }
        session.repository(table).upsertAll(
            listOf(1L to "Ada"),
            key = { it.first },
            conflictOn = listOf(id),
            update = setOf(name),
        ) { set(name, it.second) }
        val (sql, parameters) = session.calls.single()
        assertContains(sql, "INSERT INTO \"notes\" (\"id\", \"name\", \"updated_at\") VALUES (?, ?, ")
        assertContains(sql, "ON CONFLICT (\"id\") DO UPDATE SET \"name\" = EXCLUDED.\"name\"")
        assertContains(sql, "RETURNING 1 AS upserted")
        assertFalse("`" in sql)
        assertEquals(listOf("1", "Ada"), parameters)
    }
}
