package io.kotandem.data.repository

import io.kotandem.data.dialect.MySqlDialect
import io.kotandem.data.dialect.PostgresDialect
import io.kotandem.data.dialect.SqlDialect
import io.kotandem.data.dialect.SqliteDialect
import io.kotandem.data.statement.SqlParameter
import io.kotandem.data.statement.SqlResult
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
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
    fun primaryKeyLookupReusesOnlyMatchingSqlAndProjection() = runTest {
        val table = SqlTable("items", id, listOf(id, name, deleted), emptySet(), ManagedColumns(deleted = deleted)) {
            long("id") to text("name")
        }
        val pg = RecordingSession()
        pg.onFetch = { _, args -> SqlResult(table.names, listOf(listOf(args.single(), "Ada", "f"))) }
        assertEquals(1L to "Ada", table.findById(pg, 1L))
        val mysql = RecordingSession(MySqlDialect)
        mysql.onFetch = { _, _ -> SqlResult(listOf("name", "deleted", "id"), listOf(listOf("Lin", "0", "2"))) }
        assertEquals(2L to "Lin", table.findById(mysql, 2L))
        assertContains(mysql.calls.single().first, "WHERE `id` = ? AND `deleted` = FALSE")
        assertEquals(3L to "Ada", table.findById(pg, 3L))
        assertSame(pg.calls.first().first, pg.calls.last().first)
        assertContains(pg.calls.last().first, "WHERE \"id\" = $1 AND \"deleted\" = FALSE")
        pg.onFetch = { _, _ -> SqlResult(listOf("id", "name", "name"), emptyList()) }
        assertFailsWith<IllegalStateException> { table.findById(pg, 4L) }
        pg.onFetch = { _, _ -> SqlResult(table.names, listOf(listOf("5", "Ada"))) }
        assertFailsWith<IllegalStateException> { table.findById(pg, 5L) }
    }

    @Test
    fun singleColumnUpdateReusesSqlWithoutRetainingParametersOrBypassingGuards() = runTest {
        val table = SqlTable(
            "items", id, listOf(id, name, deleted, updatedAt), setOf(name),
            ManagedColumns(deleted = deleted, updatedAt = updatedAt),
        ) { long("id") to text("name") }
        for (dialect in listOf(PostgresDialect, SqliteDialect)) {
            val session = RecordingSession(dialect)
            session.onFetch = { _, args -> SqlResult(table.names, listOf(listOf(args[1], args[0], "0", "1000"))) }
            val repository = session.repository(table)
            assertEquals(1L to "Ada", repository.updateById(1L) { set(name, "Ada") })
            assertEquals(7L to "Lin", session.repository(table).updateById(7L) { set(name, "Lin") })
            val sql = session.calls.first().first
            assertSame(sql, session.calls.last().first)
            assertContains(sql, "\"updated_at\" = ${dialect.currentTimestampMillis()}")
            assertContains(sql, "WHERE \"id\" = ${dialect.placeholder(2)} AND \"deleted\" = FALSE RETURNING")
            assertFailsWith<IllegalArgumentException> { repository.updateById(2L, 1L) { set(name, "x") } }
            assertFailsWith<IllegalArgumentException> { repository.updateById(2L) { set(deleted, true) } }
            assertFailsWith<IllegalArgumentException> { repository.updateById(2L) {} }
            assertEquals(2, session.calls.size)
        }
    }

    @Test
    fun updatesShareOnlyUnboundTableMetadataAcrossSessions() = runTest {
        val table = SqlTable(
            "items", id, listOf(id, name, deleted, version), setOf(name),
            ManagedColumns(version = version, deleted = deleted),
        ) { long("id") to text("name") }
        val first = RecordingSession()
        val second = RecordingSession()
        assertSame(table.statements(first.dialect), table.statements(second.dialect))
        first.onFetch = { _, _ -> SqlResult(table.names, listOf(listOf("1", "Ada", "f", "3"))) }
        second.onFetch = { _, _ ->
            SqlResult(listOf("name", "id", "version", "deleted"), listOf(listOf("Lin", "7", "5", "f")))
        }
        val repository = first.repository(table)
        assertEquals(1L to "Ada", repository.updateById(1L, 2L) { set(name, "Ada") })
        assertEquals(7L to "Lin", second.repository(table).updateById(7L, 4L) { set(name, "Lin") })
        assertEquals(listOf("Ada", "1", "2"), first.calls.single().second)
        assertEquals(listOf("Lin", "7", "4"), second.calls.single().second)
        assertContains(second.calls.single().first, "WHERE \"id\" = $2 AND \"deleted\" = FALSE AND \"version\" = $3")
        first.onFetch = { _, _ -> SqlResult(listOf("id", "name", "deleted", "deleted"), emptyList()) }
        assertFailsWith<IllegalStateException> { repository.updateById(1L, 3L) { set(name, "Other") } }
    }

    @Test
    fun customDialectManagedExpressionsFollowEachRepository() = runTest {
        var clock = "clock_a()"
        val session = RecordingSession(object : SqlDialect by PostgresDialect {
            override fun currentTimestampMillis(): String = clock
        })
        val table = SqlTable(
            "items", id, listOf(id, name, updatedAt), setOf(name), ManagedColumns(updatedAt = updatedAt),
        ) { long("id") }
        session.onFetch = { _, _ -> SqlResult(table.names, emptyList()) }
        session.repository(table).updateById(1L) { set(name, "Ada") }
        clock = "clock_b()"
        session.repository(table).updateById(2L) { set(name, "Lin") }
        assertContains(session.calls.first().first, "\"updated_at\" = clock_a()")
        assertContains(session.calls.last().first, "\"updated_at\" = clock_b()")
    }

    @Test
    fun customDialectSqlIsNotCachedByName() = runTest {
        var marker = ":first"
        val session = RecordingSession(object : SqlDialect by PostgresDialect {
            override fun placeholder(index: Int): String = marker
        })
        val table = SqlTable("items", id, listOf(id), emptySet()) { long("id") }
        session.onFetch = { _, _ -> SqlResult(table.names, emptyList()) }
        table.findById(session, 1L)
        marker = ":second"
        table.findById(session, 2L)
        assertContains(session.calls.first().first, ":first")
        assertContains(session.calls.last().first, ":second")
    }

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
