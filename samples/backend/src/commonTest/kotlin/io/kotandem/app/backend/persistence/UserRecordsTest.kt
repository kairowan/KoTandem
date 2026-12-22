package io.kotandem.app.backend.persistence

import io.kotandem.data.pool.ConnectionPool
import io.kotandem.data.repository.repository
import io.kotandem.data.statement.SqlParameter
import io.kotandem.data.statement.SqlResult
import io.kotandem.data.transaction.Database
import io.kotandem.data.transaction.PrimaryKeyRead
import io.kotandem.data.transaction.SingleReadConnection
import io.kotandem.data.transaction.SqlSession
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest

/**
 * Project Name: KoTandem
 * Class Name: UserRecordsTest
 * Description: 验证生成仓储复用调用方的事务、按列名映射并限制可写字段。
 */
class UserRecordsTest {
    @Test
    fun injectedRepositoryJoinsTheCurrentPoolTransaction() = runTest {
        val events = mutableListOf<String>()
        val db = ConnectionPool(1, StandardTestDispatcher(testScheduler)) {
            object : SingleReadConnection {
                override fun readById(read: PrimaryKeyRead<*>): SqlResult {
                    events.add("independent")
                    return fetch(read.sql, listOf(read.parameter().encoded))
                }
                override fun begin() { events.add("begin") }
                override fun commit() { events.add("commit") }
                override fun rollback() { events.add("rollback") }
                override fun close() { events.add("close") }
                override fun query(sql: String, parameters: List<String?>): List<List<String?>> = error("Expected fetch")
                override fun fetch(sql: String, parameters: List<String?>): SqlResult {
                    events.add(sql.substringBefore(' '))
                    val name = if (sql.startsWith("UPDATE")) parameters[0] else "Ada"
                    return SqlResult(listOf("id", "username", "avatar"), listOf(listOf("u", name, null)))
                }
            }
        }
        val records: UserRecords = GeneratedUserRecords(db)
        try {
            assertEquals("Ada", records.findById("u")?.username)
            db.transaction {
                assertEquals("Ada", records.findById("u")?.username)
                assertEquals("Lin", records.updateById("u", "Lin")?.username)
            }
        } finally {
            db.close()
        }
        assertEquals(listOf("independent", "SELECT", "begin", "SELECT", "UPDATE", "commit", "close"), events)
    }

    @Test
    fun reusesTransactionAndBindsOnlyWritableFields() = runTest {
        var transactions = 0
        val calls = mutableListOf<Pair<String, List<String?>>>()
        val session = object : SqlSession {
            override suspend fun fetch(sql: String, vararg parameters: SqlParameter): SqlResult {
                calls.add(sql to parameters.map { it.encoded })
                val name = if (sql.startsWith("UPDATE")) parameters[0].encoded else "Ada"
                return SqlResult(listOf("avatar", "username", "id"), listOf(listOf(null, name, "u")))
            }

            override suspend fun query(sql: String, vararg parameters: String?): List<List<String?>> = error("Expected fetch")
        }
        val db = object : Database {
            override suspend fun <T> transaction(block: suspend SqlSession.() -> T): T {
                transactions++
                return session.block()
            }

            override suspend fun close() = Unit
        }
        val records: UserRecords = GeneratedUserRecords(db)
        val user = checkNotNull(records.findById("u"))
        assertEquals("Ada", user.username)
        assertNull(user.avatar)
        assertEquals(1, transactions)
        val input = "a', avatar = 'x"
        db.transaction {
            val scoped = GeneratedUserRecords(this)
            assertEquals("u", scoped.findById("u")?.id)
            assertEquals(input, scoped.updateById("u", input)?.username)
            assertFailsWith<IllegalArgumentException> {
                repository(UserEntityTable.mapping).updateById("u") { set(UserEntityTable.avatar, "x") }
            }
        }
        assertEquals(2, transactions)
        assertEquals(3, calls.size)
        assertEquals("""UPDATE "kotandem"."users" SET "username" = $1 WHERE "id" = $2 RETURNING "id", "username", "avatar"""",
            calls.last().first)
        assertEquals(listOf(input, "u"), calls.last().second)
    }
}
