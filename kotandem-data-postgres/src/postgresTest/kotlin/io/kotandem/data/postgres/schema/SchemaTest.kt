package io.kotandem.data.postgres.schema

import io.kotandem.data.error.ConstraintViolation
import io.kotandem.data.postgres.connection.postgres
import io.kotandem.data.schema.ColumnSchema
import io.kotandem.data.schema.Migration
import io.kotandem.data.schema.MigrationConflict
import io.kotandem.data.schema.ScalarType
import io.kotandem.data.schema.TableSchema
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import kotlinx.coroutines.runBlocking
import platform.posix.getenv
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Project Name: KoTandem
 * Class Name: SchemaTest
 * Description: 在隔离的 PostgreSQL 中验证实体与目录比对、版本追加和失败时的原子回滚。
 */
@OptIn(ExperimentalForeignApi::class)
class SchemaTest {
    private val info = checkNotNull(getenv("KOTANDEM_TEST_POSTGRES")?.toKString())
    private val id = ColumnSchema("id", ScalarType.LONG, false, false)
    private val title = ColumnSchema("title", ScalarType.STRING, true, true)
    private val tables = listOf(TableSchema("sample.notes", "id", listOf(id, title)))
    private val first = Migration(1, "notes", "1".repeat(64), listOf(
        "CREATE TABLE sample.notes (id bigint PRIMARY KEY, title varchar(64), active boolean NOT NULL DEFAULT true)"
    ))

    @Test
    fun rollsBackSchemaChangesAndHistoryTogether(): Unit = runBlocking {
        val db = postgres(info)
        try {
            val bad = Migration(2, "invalid", "2".repeat(64), listOf("ALTER TABLE sample.notes ALTER COLUMN title SET NOT NULL"))
            val error = assertFailsWith<SchemaMismatch> { db.migrate("sample", listOf(first, bad), tables) }
            assertEquals("nullability", error.reason)
            assertEquals(0, db.migrationStatus("sample", listOf(first)).version)
            assertEquals(1, db.migrate("sample", listOf(first), tables).applied)
            val broken = Migration(2, "broken", "3".repeat(64), listOf(
                "INSERT INTO sample.notes(id) VALUES (1)", "INSERT INTO sample.notes(id) VALUES (1)"
            ))
            assertFailsWith<ConstraintViolation> { db.migrate("sample", listOf(first, broken), tables) }
            assertEquals(1, db.migrationStatus("sample", listOf(first, broken)).pending)
            assertEquals("0", db.transaction { query("SELECT count(*) FROM sample.notes").single().single() })
            val next = Migration(2, "extra", "4".repeat(64), listOf("ALTER TABLE sample.notes ADD revision integer"))
            assertEquals(1, db.migrate("sample", listOf(first, next), tables).applied)
            assertFailsWith<MigrationConflict> { db.migrationStatus("sample", listOf(first)) }
        } finally {
            db.close()
        }
    }

    @Test
    fun requiresCompatibleColumnsAndSinglePrimaryKey(): Unit = runBlocking {
        val db = postgres(info)
        try {
            db.transaction {
                query("CREATE SCHEMA checks")
                query("CREATE TABLE checks.notes(id bigint PRIMARY KEY, title text, active boolean NOT NULL, revision int)")
                query("CREATE TABLE checks.pairs(id bigint, title text, PRIMARY KEY(id, title))")
                query("CREATE TABLE checks.derived(id bigint PRIMARY KEY, title text GENERATED ALWAYS AS (id::text) STORED)")
                val active = ColumnSchema("active", ScalarType.BOOLEAN, false, true)
                val revision = ColumnSchema("revision", ScalarType.INT, true, false)
                validateSchema(listOf(TableSchema("checks.notes", "id", listOf(id, active, title, revision))))
                suspend fun mismatch(table: String, field: ColumnSchema) = assertFailsWith<SchemaMismatch> {
                    validateSchema(listOf(TableSchema("checks.$table", "id", listOf(id, field))))
                }.reason
                assertEquals("table", mismatch("missing", title))
                assertEquals("column", mismatch("notes", ColumnSchema("missing", ScalarType.INT, true, false)))
                assertEquals("type", mismatch("notes", ColumnSchema("revision", ScalarType.LONG, true, false)))
                assertEquals("primary_key", mismatch("pairs", title))
                assertEquals("generated", mismatch("derived", title))
            }
        } finally {
            db.close()
        }
    }
}
