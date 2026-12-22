package io.kotandem.data.mysql.schema

import io.kotandem.data.schema.ColumnSchema
import io.kotandem.data.schema.Migration
import io.kotandem.data.schema.MigrationConflict
import io.kotandem.data.schema.ScalarType
import io.kotandem.data.schema.TableSchema
import io.kotandem.data.statement.SqlParameter
import io.kotandem.data.transaction.Database
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import platform.posix.getenv
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import io.kotandem.data.mysql.connection.mysql

/**
 * Project Name: KoTandem
 * Class Name: MysqlMigrationTest
 * Description: 在真实 MariaDB 中验证 MySQL 迁移锁、历史冲突、目录快照和结构校验。
 */
@OptIn(ExperimentalForeignApi::class)
class MysqlMigrationTest {
    private val table = "kotandem_mysql_test.kt_mysql_migrated"
    private val schema = TableSchema(
        table,
        "id",
        listOf(
            ColumnSchema("id", ScalarType.STRING, false, false),
            ColumnSchema("name", ScalarType.STRING, false, true),
        ),
    )
    private val scripts = listOf(
        Migration(
            1,
            "create_items",
            "a".repeat(64),
            listOf("CREATE TABLE IF NOT EXISTS $table (id VARCHAR(64) PRIMARY KEY, name VARCHAR(200) NOT NULL)"),
        ),
        Migration(
            2,
            "seed_items",
            "b".repeat(64),
            listOf("INSERT INTO $table (id, name) VALUES ('1', 'Ada')"),
        ),
    )

    private fun environment(): String? = getenv("KOTANDEM_MYSQL_TEST")?.toKString()

    private fun databaseName(): String =
        getenv("KOTANDEM_MYSQL_TEST_DATABASE")?.toKString() ?: "kotandem_mysql_test"

    private fun database(): Database = mysql(
        host = getenv("KOTANDEM_MYSQL_TEST_HOST")?.toKString() ?: "127.0.0.1",
        port = (getenv("KOTANDEM_MYSQL_TEST_PORT")?.toKString() ?: "13306").toInt(),
        database = databaseName(),
        username = getenv("KOTANDEM_MYSQL_TEST_USER")?.toKString() ?: "kotandem",
        password = getenv("KOTANDEM_MYSQL_TEST_PASSWORD")?.toKString() ?: "kotandem_test",
    )

    @Test
    fun migratesWithLockHistorySnapshotAndValidation(): Unit = runBlocking {
        if (environment() == null) return@runBlocking
        val database = database()
        try {
            database.transaction {
                fetch("DROP TABLE IF EXISTS $table")
                fetch("DROP TABLE IF EXISTS `kotandem_mysql_test`.`kotandem_migrations`")
            }
            val before = database.mysqlMigrationStatus(databaseName(), scripts)
            assertEquals(0, before.version)
            assertEquals(2, before.pending)
            val first = database.migrateMysql(databaseName(), scripts, listOf(schema))
            assertEquals(2, first.version)
            assertEquals(2, first.applied)
            assertEquals(0, first.pending)
            val again = database.migrateMysql(databaseName(), scripts, listOf(schema))
            assertEquals(0, again.applied)
            database.transaction {
                val snapshot = mysqlSchemaSnapshot(listOf(table)).single()
                assertEquals(listOf("id", "name"), snapshot.columns.map { it.name })
                assertEquals(listOf(ScalarType.STRING, ScalarType.STRING), snapshot.columns.map { it.type })
                validateMysqlSchema(listOf(schema))
            }
            assertFailsWith<MigrationConflict> {
                database.mysqlMigrationStatus(
                    databaseName(),
                    listOf(Migration(1, "create_items", "c".repeat(64), scripts[0].statements), scripts[1]),
                )
            }
            val wrong = TableSchema(table, "id", listOf(
                ColumnSchema("id", ScalarType.INT, false, false),
                ColumnSchema("name", ScalarType.STRING, false, true),
            ))
            assertFailsWith<MysqlSchemaMismatch> {
                database.transaction { validateMysqlSchema(listOf(wrong)) }
            }
            assertTrue(database.mysqlMigrationStatus(databaseName(), scripts).pending == 0)
            database.transaction { fetch("DROP TABLE IF EXISTS $table") }
        } finally {
            database.close()
        }
    }

    @Test
    fun migrationWaitsForNamedLockBeforeReadingHistory(): Unit = runBlocking {
        if (environment() == null) return@runBlocking
        val database = database()
        try {
            database.transaction {
                fetch("DROP TABLE IF EXISTS $table")
                fetch("DROP TABLE IF EXISTS `kotandem_mysql_test`.`kotandem_migrations`")
            }
            val acquired = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val lock = "kotandem_migrate_${databaseName().take(44)}"
            val holder = launch {
                database.transaction {
                    fetch("SELECT GET_LOCK(\$1, 0) AS acquired", SqlParameter.text(lock)).one { int("acquired") }
                    acquired.complete(Unit)
                    release.await()
                    fetch("SELECT RELEASE_LOCK(\$1) AS released", SqlParameter.text(lock))
                }
            }
            acquired.await()
            val migration = async { database.migrateMysql(databaseName(), scripts, listOf(schema)) }
            delay(250)
            assertFalse(migration.isCompleted, "Migration must wait for the named lock")
            release.complete(Unit)
            holder.join()
            assertEquals(2, migration.await().applied)
            database.transaction {
                fetch("DROP TABLE IF EXISTS $table")
                fetch("DROP TABLE IF EXISTS `kotandem_mysql_test`.`kotandem_migrations`")
            }
        } finally {
            database.close()
        }
    }
}
