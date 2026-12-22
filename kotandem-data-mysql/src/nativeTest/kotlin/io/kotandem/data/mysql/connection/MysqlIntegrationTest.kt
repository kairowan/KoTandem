package io.kotandem.data.mysql.connection

import io.kotandem.data.repository.Column
import io.kotandem.data.repository.ManagedColumns
import io.kotandem.data.repository.SqlTable
import io.kotandem.data.repository.repository
import io.kotandem.data.statement.SqlParameter
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import kotlinx.coroutines.runBlocking
import platform.posix.getenv
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Project Name: KoTandem
 * Class Name: MysqlIntegrationTest
 * Description: 在 KOTANDEM_MYSQL_TEST 指定的真实 MySQL/MariaDB 中验证仓储 CRUD、批量写入、回滚与时间字段。
 */
@OptIn(ExperimentalForeignApi::class)
class MysqlIntegrationTest {
    private val id = Column<String>("id", SqlParameter::text)
    private val name = Column<String>("name", SqlParameter::text)
    private val created = Column<Long>("created", SqlParameter::long)
    private val version = Column<Long>("version", SqlParameter::long)
    private val deleted = Column<Boolean>("deleted", SqlParameter::boolean)
    private val table = SqlTable<Pair<String, String>, String>(
        "kotandem_mysql_test.kt_mysql_items",
        id,
        listOf(id, name),
        setOf(name),
    ) { text("id") to text("name") }
    private val timed = SqlTable<Pair<String, String>, String>(
        "kotandem_mysql_test.kt_mysql_timed_items",
        id,
        listOf(id, name, created),
        setOf(name),
        ManagedColumns(createdAt = created),
    ) { text("id") to text("name") }
    private val versioned = SqlTable<Pair<String, String>, String>(
        "kotandem_mysql_test.kt_mysql_versioned",
        id,
        listOf(id, name, version),
        setOf(name),
        ManagedColumns(version = version),
    ) { text("id") to text("name") }
    private val softDeleted = SqlTable<Pair<String, String>, String>(
        "kotandem_mysql_test.kt_mysql_soft_deleted",
        id,
        listOf(id, name, version, deleted),
        setOf(name),
        ManagedColumns(version = version, deleted = deleted),
    ) { text("id") to text("name") }
    private val softUpsert = SqlTable<Pair<String, String>, String>(
        "kotandem_mysql_test.kt_mysql_soft_upsert",
        id,
        listOf(id, name, deleted),
        setOf(name),
        ManagedColumns(deleted = deleted),
    ) { text("id") to text("name") }

    @Test
    fun repositoryCrudBatchUpsertAndRollback(): Unit = runBlocking {
        if (getenv("KOTANDEM_MYSQL_TEST") == null) return@runBlocking
        val database = mysql(
            host = getenv("KOTANDEM_MYSQL_TEST_HOST")?.toKString() ?: "127.0.0.1",
            port = (getenv("KOTANDEM_MYSQL_TEST_PORT")?.toKString() ?: "13306").toInt(),
            database = getenv("KOTANDEM_MYSQL_TEST_DATABASE")?.toKString() ?: "kotandem_mysql_test",
            username = getenv("KOTANDEM_MYSQL_TEST_USER")?.toKString() ?: "kotandem",
            password = getenv("KOTANDEM_MYSQL_TEST_PASSWORD")?.toKString() ?: "kotandem_test",
        )
        try {
            database.transaction { fetch("DROP TABLE IF EXISTS kotandem_mysql_test.kt_mysql_items") }
            database.transaction {
                fetch(
                    "CREATE TABLE kotandem_mysql_test.kt_mysql_items (" +
                        "id varchar(64) PRIMARY KEY, name varchar(200) NOT NULL)",
                )
            }
            database.transaction {
                assertEquals("1" to "Ada", repository(table).insert("1") { set(name, "Ada") })
                assertEquals("2" to "Lin", repository(table).insert("2") { set(name, "Lin") })
                assertEquals("1" to "Ada II", repository(table).updateById("1") { set(name, "Ada II") })
                assertEquals("1" to "Ada II", repository(table).findById("1"))
                assertEquals(2, repository(table).list(limit = 10).size)
                assertEquals(
                    2,
                    repository(table).insertAll(listOf("3" to "Three", "4" to "Four"), key = { it.first }) {
                        set(name, it.second)
                    },
                )
                assertEquals(
                    2,
                    repository(table).updateAll(
                        listOf("3" to "Three II", "4" to "Four II"),
                        key = { it.first },
                    ) { set(name, it.second) },
                )
                assertEquals(
                    2,
                    repository(table).upsertAll(
                        listOf("1" to "Ada III", "5" to "Five"),
                        key = { it.first },
                        conflictOn = listOf(id),
                        update = setOf(name),
                    ) { set(name, it.second) },
                )
                assertEquals("1" to "Ada III", repository(table).findById("1"))
                assertEquals("5" to "Five", repository(table).findById("5"))
                assertEquals("2" to "Lin", repository(table).deleteById("2"))
                assertNull(repository(table).findById("2"))
            }
            try {
                database.transaction {
                    repository(table).insert("6") { set(name, "Rolled back") }
                    error("rollback")
                }
            } catch (_: IllegalStateException) {
                // expected
            }
            database.transaction { assertNull(repository(table).findById("6")) }
            database.transaction { fetch("DROP TABLE kotandem_mysql_test.kt_mysql_items") }
        } finally {
            database.close()
        }
    }

    @Test
    fun managedTimestampIsEvaluatedByMysql(): Unit = runBlocking {
        if (getenv("KOTANDEM_MYSQL_TEST") == null) return@runBlocking
        val database = mysql(
            host = getenv("KOTANDEM_MYSQL_TEST_HOST")?.toKString() ?: "127.0.0.1",
            port = (getenv("KOTANDEM_MYSQL_TEST_PORT")?.toKString() ?: "13306").toInt(),
            database = getenv("KOTANDEM_MYSQL_TEST_DATABASE")?.toKString() ?: "kotandem_mysql_test",
            username = getenv("KOTANDEM_MYSQL_TEST_USER")?.toKString() ?: "kotandem",
            password = getenv("KOTANDEM_MYSQL_TEST_PASSWORD")?.toKString() ?: "kotandem_test",
        )
        try {
            database.transaction { fetch("DROP TABLE IF EXISTS kotandem_mysql_test.kt_mysql_timed_items") }
            database.transaction {
                fetch(
                    "CREATE TABLE kotandem_mysql_test.kt_mysql_timed_items (" +
                        "id varchar(64) PRIMARY KEY, name varchar(200) NOT NULL, created BIGINT NOT NULL)",
                )
                assertEquals("1" to "Timed", repository(timed).insert("1") { set(name, "Timed") })
                assertEquals("1" to "Timed", repository(timed).findById("1"))
            }
            database.transaction { fetch("DROP TABLE kotandem_mysql_test.kt_mysql_timed_items") }
        } finally {
            database.close()
        }
    }

    @Test
    fun optimisticLockAndSoftDeleteReturnTheAffectedRow(): Unit = runBlocking {
        if (getenv("KOTANDEM_MYSQL_TEST") == null) return@runBlocking
        val database = mysql(
            host = getenv("KOTANDEM_MYSQL_TEST_HOST")?.toKString() ?: "127.0.0.1",
            port = (getenv("KOTANDEM_MYSQL_TEST_PORT")?.toKString() ?: "13306").toInt(),
            database = getenv("KOTANDEM_MYSQL_TEST_DATABASE")?.toKString() ?: "kotandem_mysql_test",
            username = getenv("KOTANDEM_MYSQL_TEST_USER")?.toKString() ?: "kotandem",
            password = getenv("KOTANDEM_MYSQL_TEST_PASSWORD")?.toKString() ?: "kotandem_test",
        )
        try {
            database.transaction { fetch("DROP TABLE IF EXISTS kotandem_mysql_test.kt_mysql_versioned") }
            database.transaction { fetch("DROP TABLE IF EXISTS kotandem_mysql_test.kt_mysql_soft_deleted") }
            database.transaction { fetch("DROP TABLE IF EXISTS kotandem_mysql_test.kt_mysql_soft_upsert") }
            database.transaction {
                fetch(
                    "CREATE TABLE kotandem_mysql_test.kt_mysql_versioned (" +
                        "id varchar(64) PRIMARY KEY, name varchar(200) NOT NULL, " +
                        "version bigint NOT NULL DEFAULT 0)",
                )
            }
            database.transaction {
                fetch(
                    "CREATE TABLE kotandem_mysql_test.kt_mysql_soft_upsert (" +
                        "id varchar(64) PRIMARY KEY, name varchar(200) NOT NULL, " +
                        "deleted tinyint(1) NOT NULL DEFAULT 0)",
                )
            }
            database.transaction {
                fetch(
                    "CREATE TABLE kotandem_mysql_test.kt_mysql_soft_deleted (" +
                        "id varchar(64) PRIMARY KEY, name varchar(200) NOT NULL, " +
                        "version bigint NOT NULL DEFAULT 0, deleted tinyint(1) NOT NULL DEFAULT 0)",
                )
            }
            database.transaction {
                assertEquals("1" to "Ada", repository(versioned).insert("1") { set(name, "Ada") })
                assertEquals("1" to "Ada II", repository(versioned).updateById("1", 0L) { set(name, "Ada II") })
                assertNull(repository(versioned).updateById("1", 0L) { set(name, "Stale") })
                assertEquals("1" to "Ada II", repository(versioned).findById("1"))
                assertEquals("1" to "Soft", repository(softDeleted).insert("1") { set(name, "Soft") })
                assertEquals("1" to "Soft", repository(softDeleted).deleteById("1", 0L))
                assertNull(repository(softDeleted).findById("1"))
                assertEquals(0, repository(softDeleted).list(limit = 10).size)
                assertEquals("1" to "First", repository(softUpsert).insert("1") { set(name, "First") })
                assertEquals("1" to "First", repository(softUpsert).deleteById("1"))
                assertEquals(
                    0,
                    repository(softUpsert).upsertAll(
                        listOf("1" to "Revived"),
                        key = { it.first },
                        conflictOn = listOf(id),
                        update = setOf(name),
                    ) { set(name, it.second) },
                )
                assertNull(repository(softUpsert).findById("1"))
                assertEquals("2" to "Second", repository(softUpsert).insert("2") { set(name, "Second") })
                assertEquals(
                    1,
                    repository(softUpsert).upsertAll(
                        listOf("2" to "Second II"),
                        key = { it.first },
                        conflictOn = listOf(id),
                        update = setOf(name),
                    ) { set(name, it.second) },
                )
                assertEquals("2" to "Second II", repository(softUpsert).findById("2"))
            }
            database.transaction { fetch("DROP TABLE IF EXISTS kotandem_mysql_test.kt_mysql_versioned") }
            database.transaction { fetch("DROP TABLE IF EXISTS kotandem_mysql_test.kt_mysql_soft_deleted") }
            database.transaction { fetch("DROP TABLE IF EXISTS kotandem_mysql_test.kt_mysql_soft_upsert") }
        } finally {
            database.close()
        }
    }
}
