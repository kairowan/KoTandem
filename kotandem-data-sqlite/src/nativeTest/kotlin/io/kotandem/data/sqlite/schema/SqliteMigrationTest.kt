package io.kotandem.data.sqlite.schema

import io.kotandem.data.schema.ColumnSchema
import io.kotandem.data.schema.Migration
import io.kotandem.data.schema.MigrationConflict
import io.kotandem.data.schema.ScalarType
import io.kotandem.data.schema.TableSchema
import io.kotandem.data.sqlite.connection.sqlite
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Project Name: KoTandem
 * Class Name: SqliteMigrationTest
 * Description: 验证 SQLite 空库迁移、重复执行、历史冲突、目录快照和结构校验。
 */
class SqliteMigrationTest {
    private val table = TableSchema(
        "main.kt_sqlite_items",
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
            listOf(
                "CREATE TABLE kt_sqlite_items (" +
                    "id TEXT PRIMARY KEY NOT NULL, name TEXT NOT NULL)",
            ),
        ),
    )

    @Test
    fun migratesValidatesSnapshotsAndDetectsHistoryConflicts(): Unit = runBlocking {
        val database = sqlite(":memory:")
        try {
            assertEquals(1, database.sqliteMigrationStatus(scripts).pending)
            val first = database.migrateSqlite(scripts, listOf(table))
            assertEquals(1, first.applied)
            assertEquals(1, first.version)
            assertEquals(0, database.migrateSqlite(scripts, listOf(table)).applied)
            database.transaction {
                val snapshot = sqliteSchemaSnapshot(listOf("main.kt_sqlite_items")).single()
                assertEquals(listOf("id", "name"), snapshot.columns.map { it.name })
                assertEquals(listOf(ScalarType.STRING, ScalarType.STRING), snapshot.columns.map { it.type })
                validateSqliteSchema(listOf(table))
            }
            assertFailsWith<MigrationConflict> {
                database.sqliteMigrationStatus(
                    listOf(Migration(1, "create_items", "b".repeat(64), scripts[0].statements)),
                )
            }
            val wrong = TableSchema(
                "main.kt_sqlite_items",
                "id",
                listOf(
                    ColumnSchema("id", ScalarType.INT, false, false),
                    ColumnSchema("name", ScalarType.STRING, false, true),
                ),
            )
            assertFailsWith<SqliteSchemaMismatch> {
                database.transaction { validateSqliteSchema(listOf(wrong)) }
            }
        } finally {
            database.close()
        }
    }
}
