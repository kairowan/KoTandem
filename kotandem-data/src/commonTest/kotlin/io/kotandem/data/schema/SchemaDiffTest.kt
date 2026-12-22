package io.kotandem.data.schema

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: SchemaDiffTest
 * Description: 验证实体声明与目录快照的纯结构比较覆盖表、列、类型、空值、主键与生成列差异。
 */
class SchemaDiffTest {
    private fun column(
        name: String,
        type: ScalarType,
        nullable: Boolean,
        primaryKey: Boolean = false,
        generated: Boolean = false,
    ) = SchemaColumnSnapshot(name, type, type.name.lowercase(), nullable, primaryKey, generated)

    private fun expectedColumn(
        name: String,
        type: ScalarType,
        nullable: Boolean,
        writable: Boolean = false,
        generated: Boolean = false,
    ) = ColumnSchema(name, type, nullable, writable, generated)

    @Test
    fun equivalentScalarTypesMatchRegardlessOfTheirDatabaseTypeName() {
        val expected = listOf(
            TableSchema(
                "app.users", "id",
                listOf(
                    expectedColumn("id", ScalarType.LONG, false),
                    expectedColumn("name", ScalarType.STRING, false, writable = true),
                    expectedColumn("bio", ScalarType.STRING, true),
                    expectedColumn("active", ScalarType.BOOLEAN, false, writable = true),
                    expectedColumn("age", ScalarType.INT, true),
                ),
            )
        )
        val actual = listOf(
            SchemaTableSnapshot(
                "app.users",
                listOf(
                    SchemaColumnSnapshot("id", ScalarType.LONG, "bigint", false, true, false),
                    SchemaColumnSnapshot("name", ScalarType.STRING, "character varying(80)", false, false, false),
                    SchemaColumnSnapshot("bio", ScalarType.STRING, "text", true, false, false),
                    SchemaColumnSnapshot("active", ScalarType.BOOLEAN, "boolean", false, false, false),
                    SchemaColumnSnapshot("age", ScalarType.INT, "integer", true, false, false),
                ),
            )
        )
        val diff = SchemaDiff(expected, actual)
        assertTrue(diff.matches)
        assertTrue(diff.differences.isEmpty())
    }

    @Test
    fun reportsMissingAndExtraTablesAndColumns() {
        val expected = listOf(
            TableSchema(
                "app.users", "id",
                listOf(
                    expectedColumn("id", ScalarType.LONG, false),
                    expectedColumn("missing", ScalarType.STRING, true),
                ),
            ),
            TableSchema("app.gone", "id", listOf(expectedColumn("id", ScalarType.LONG, false))),
        )
        val actual = listOf(
            SchemaTableSnapshot(
                "app.users",
                listOf(
                    column("id", ScalarType.LONG, false, primaryKey = true),
                    column("legacy", ScalarType.INT, true),
                ),
            ),
            SchemaTableSnapshot("app.legacy", listOf(column("id", ScalarType.LONG, false, primaryKey = true))),
        )
        val diff = SchemaDiff(expected, actual)
        assertFalse(diff.matches)
        assertEquals(
            listOf(
                SchemaDifference("app.users", "missing", SchemaDifferenceKind.MISSING_COLUMN, expected = "STRING"),
                SchemaDifference("app.users", "legacy", SchemaDifferenceKind.UNEXPECTED_COLUMN, actual = "int"),
                SchemaDifference("app.gone", null, SchemaDifferenceKind.MISSING_TABLE),
                SchemaDifference("app.legacy", null, SchemaDifferenceKind.UNEXPECTED_TABLE),
            ),
            diff.differences,
        )
    }

    @Test
    fun reportsTypeNullabilityPrimaryKeyAndGeneratedDifferences() {
        val expected = listOf(
            TableSchema(
                "app.items", "id",
                listOf(
                    expectedColumn("id", ScalarType.LONG, false),
                    expectedColumn("name", ScalarType.STRING, false, writable = true),
                    expectedColumn("total", ScalarType.LONG, false, generated = true),
                    expectedColumn("note", ScalarType.STRING, true),
                ),
            )
        )
        val actual = listOf(
            SchemaTableSnapshot(
                "app.items",
                listOf(
                    column("id", ScalarType.LONG, false, primaryKey = false),
                    column("name", ScalarType.STRING, true),
                    column("total", ScalarType.INT, true, generated = false),
                    column("note", ScalarType.LONG, true),
                ),
            )
        )
        val diff = SchemaDiff(expected, actual)
        assertEquals(
            listOf(
                SchemaDifference(
                    "app.items", "id", SchemaDifferenceKind.PRIMARY_KEY, expected = "true", actual = "false",
                ),
                SchemaDifference(
                    "app.items", "name", SchemaDifferenceKind.NULLABILITY, expected = "false", actual = "true",
                ),
                SchemaDifference(
                    "app.items", "total", SchemaDifferenceKind.TYPE, expected = "LONG", actual = "int",
                ),
                SchemaDifference(
                    "app.items", "total", SchemaDifferenceKind.NULLABILITY, expected = "false", actual = "true",
                ),
                SchemaDifference(
                    "app.items", "total", SchemaDifferenceKind.GENERATED, expected = "true", actual = "false",
                ),
                SchemaDifference(
                    "app.items", "note", SchemaDifferenceKind.TYPE, expected = "STRING", actual = "long",
                ),
            ),
            diff.differences,
        )
    }
}
