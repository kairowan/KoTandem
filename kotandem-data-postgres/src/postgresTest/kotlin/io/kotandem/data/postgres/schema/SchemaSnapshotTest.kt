package io.kotandem.data.postgres.schema

import io.kotandem.data.postgres.connection.postgres
import io.kotandem.data.schema.ColumnSchema
import io.kotandem.data.schema.ScalarType
import io.kotandem.data.schema.SchemaDiff
import io.kotandem.data.schema.SchemaDifferenceKind
import io.kotandem.data.schema.TableSchema
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import kotlinx.coroutines.runBlocking
import platform.posix.getenv
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: SchemaSnapshotTest
 * Description: 在隔离的 PostgreSQL 中验证系统目录快照与实体声明的结构差异比较。
 */
@OptIn(ExperimentalForeignApi::class)
class SchemaSnapshotTest {
    private val info = checkNotNull(getenv("KOTANDEM_TEST_POSTGRES")?.toKString())

    @Test
    fun snapshotsCatalogStructureAndDiffReportsDrift(): Unit = runBlocking {
        val db = postgres(info)
        try {
            db.transaction {
                query("DROP SCHEMA IF EXISTS diff_check CASCADE")
                query("CREATE SCHEMA diff_check")
                query(
                    """CREATE TABLE diff_check.notes (
                        id bigint PRIMARY KEY,
                        title varchar(80) NOT NULL,
                        extra integer,
                        total bigint GENERATED ALWAYS AS (id * 2) STORED
                    )"""
                )
                query("CREATE TABLE diff_check.legacy (id bigint PRIMARY KEY)")
            }
            val snapshots = db.transaction {
                schemaSnapshot(listOf("diff_check.notes", "diff_check.absent"))
            }
            val notes = snapshots.single()
            assertEquals("diff_check.notes", notes.table)
            assertEquals(listOf("id", "title", "extra", "total"), notes.columns.map { it.name })
            val id = notes.columns.first { it.name == "id" }
            assertEquals(ScalarType.LONG, id.type)
            assertEquals("bigint", id.databaseType)
            assertTrue(id.primaryKey)
            assertFalse(id.nullable)
            val title = notes.columns.first { it.name == "title" }
            assertEquals(ScalarType.STRING, title.type)
            assertEquals("character varying(80)", title.databaseType)
            assertFalse(title.nullable)
            val total = notes.columns.first { it.name == "total" }
            assertEquals(ScalarType.LONG, total.type)
            assertTrue(total.generated)

            val expected = listOf(
                TableSchema(
                    "diff_check.notes", "id",
                    listOf(
                        ColumnSchema("id", ScalarType.LONG, false, false),
                        ColumnSchema("title", ScalarType.STRING, true, true),
                        ColumnSchema("body", ScalarType.STRING, true, false),
                        ColumnSchema("total", ScalarType.LONG, false, false, generated = true),
                    ),
                )
            )
            val diff = SchemaDiff(expected, snapshots)
            val pairs = diff.differences.map { it.kind to it.column }.toSet()
            assertTrue(SchemaDifferenceKind.NULLABILITY to "title" in pairs)
            assertTrue(SchemaDifferenceKind.MISSING_COLUMN to "body" in pairs)
            assertTrue(SchemaDifferenceKind.UNEXPECTED_COLUMN to "extra" in pairs)
            assertTrue(SchemaDifferenceKind.NULLABILITY to "total" in pairs)
            assertTrue(pairs.none { it.second == "total" && it.first == SchemaDifferenceKind.GENERATED })

            val all = db.transaction { schemaSnapshot("diff_check") }
            assertEquals(listOf("diff_check.legacy", "diff_check.notes"), all.map { it.table })
            val withTables = SchemaDiff(expected, all)
            assertTrue(
                withTables.differences.any {
                    it.kind == SchemaDifferenceKind.UNEXPECTED_TABLE && it.table == "diff_check.legacy"
                }
            )
        } finally {
            db.close()
        }
    }
}
