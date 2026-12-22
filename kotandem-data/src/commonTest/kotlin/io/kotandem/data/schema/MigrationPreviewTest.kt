package io.kotandem.data.schema

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: MigrationPreviewTest
 * Description: 验证迁移预览的操作摘要、事务包络识别和破坏性风险标记不把注释或字面量误判为 SQL。
 */
class MigrationPreviewTest {
    private fun migration(version: Int, vararg statements: String) =
        Migration(version, "change_$version", version.toString().repeat(64), statements.toList())

    @Test
    fun additiveMigrationHasNoRiskAndKeepsManagedTransactionBoundary() {
        val preview = MigrationPreview.of(
            migration(1, "ALTER TABLE app.users ADD COLUMN note text")
        )
        assertEquals(1, preview.version)
        assertEquals("change_1", preview.name)
        assertTrue(preview.inTransaction)
        assertEquals(1, preview.statementCount)
        assertEquals(mapOf(MigrationOperation.ALTER to 1), preview.operationCounts)
        assertTrue(preview.risks.isEmpty())
        val change = preview.changes.single()
        assertEquals(1, change.statement)
        assertEquals(MigrationOperation.ALTER, change.operation)
        assertTrue(change.risks.isEmpty())
        assertFalse(MigrationRisk.NO_TRANSACTION in preview.risks)
    }

    @Test
    fun marksDropColumnAndUnfilteredDmlAsDataLossCandidates() {
        val preview = MigrationPreview.of(
            migration(
                2,
                "ALTER TABLE app.users DROP COLUMN bio",
                "DELETE FROM app.users",
                "UPDATE app.users SET active = false WHERE id = 'kept'",
            )
        )
        assertEquals(3, preview.statementCount)
        assertEquals(listOf(MigrationRisk.DROP_COLUMN, MigrationRisk.DATA_LOSS_CANDIDATE), preview.changes[0].risks)
        assertEquals(
            listOf(MigrationRisk.DELETE_WITHOUT_WHERE, MigrationRisk.DATA_LOSS_CANDIDATE),
            preview.changes[1].risks,
        )
        assertTrue(preview.changes[2].risks.isEmpty())
        assertEquals(
            listOf(
                MigrationRisk.DROP_COLUMN,
                MigrationRisk.DELETE_WITHOUT_WHERE,
                MigrationRisk.DATA_LOSS_CANDIDATE,
            ),
            preview.risks,
        )
        assertEquals(
            listOf(MigrationOperation.ALTER, MigrationOperation.UPDATE, MigrationOperation.DELETE),
            preview.operationCounts.keys.toList(),
        )
    }

    @Test
    fun distinguishesDropTableDropOtherAndTypeChanges() {
        val preview = MigrationPreview.of(
            migration(
                3,
                "ALTER TABLE app.users ALTER COLUMN id SET DATA TYPE integer",
                "DROP TABLE app.legacy",
                "DROP INDEX app.legacy_name",
                "UPDATE app.users SET active = false",
            )
        )
        assertEquals(
            listOf(MigrationRisk.TYPE_CHANGE, MigrationRisk.DATA_LOSS_CANDIDATE),
            preview.changes[0].risks,
        )
        assertEquals(
            listOf(MigrationRisk.DROP_TABLE, MigrationRisk.DATA_LOSS_CANDIDATE),
            preview.changes[1].risks,
        )
        assertEquals(listOf(MigrationRisk.DROP_OTHER), preview.changes[2].risks)
        assertEquals(
            listOf(MigrationRisk.UPDATE_WITHOUT_WHERE, MigrationRisk.DATA_LOSS_CANDIDATE),
            preview.changes[3].risks,
        )
        assertEquals(
            listOf(
                MigrationRisk.DROP_TABLE,
                MigrationRisk.DROP_OTHER,
                MigrationRisk.UPDATE_WITHOUT_WHERE,
                MigrationRisk.TYPE_CHANGE,
                MigrationRisk.DATA_LOSS_CANDIDATE,
            ),
            preview.risks,
        )
    }

    @Test
    fun ignoresKeywordsInsideCommentsLiteralsQuotedIdentifiersAndDollarQuotes() {
        val preview = MigrationPreview.of(
            migration(
                4,
                "ALTER TABLE app.users /* DROP COLUMN bio */ ADD COLUMN note text DEFAULT 'DROP TABLE x'",
                "COMMENT ON TABLE app.users IS 'DELETE FROM app.users'",
                "CREATE FUNCTION app.f() RETURNS void LANGUAGE sql AS \$\$ DELETE FROM app.users \$\$",
                "ALTER TABLE app.users ADD COLUMN \"drop column\" text",
            )
        )
        assertTrue(preview.risks.isEmpty())
        assertEquals(
            listOf(MigrationOperation.ALTER, MigrationOperation.COMMENT, MigrationOperation.CREATE, MigrationOperation.ALTER),
            preview.changes.map { it.operation },
        )
    }

    @Test
    fun detectsTransactionEnvelopeOnlyWhenBothBoundariesArePresent() {
        val body = "CREATE TABLE app.notes (id integer)"
        val bare = MigrationPreview.ofStatements(1, "notes", listOf(body))
        assertFalse(bare.inTransaction)
        assertEquals(listOf(MigrationRisk.NO_TRANSACTION), bare.risks)
        assertEquals(mapOf(MigrationOperation.CREATE to 1), bare.operationCounts)

        val wrapped = MigrationPreview.ofStatements(1, "notes", listOf("BEGIN", body, "COMMIT"))
        assertTrue(wrapped.inTransaction)
        assertEquals(1, wrapped.statementCount)
        assertEquals(MigrationOperation.CREATE, wrapped.changes.single().operation)
        assertEquals(1, wrapped.changes.single().statement)
        assertTrue(wrapped.risks.isEmpty())

        val incomplete = MigrationPreview.ofStatements(1, "notes", listOf("BEGIN", body))
        assertFalse(incomplete.inTransaction)
        assertTrue(MigrationRisk.NO_TRANSACTION in incomplete.risks)
    }

    @Test
    fun reportsTruncateOnlyWhenStatementsAreNotRestrictedToManagedAllowlist() {
        val preview = MigrationPreview.ofStatements(1, "cleanup", listOf("BEGIN", "TRUNCATE app.notes", "COMMIT"))
        assertTrue(preview.inTransaction)
        assertEquals(MigrationOperation.TRUNCATE, preview.changes.single().operation)
        assertEquals(
            listOf(MigrationRisk.TRUNCATE, MigrationRisk.DATA_LOSS_CANDIDATE),
            preview.changes.single().risks,
        )
    }
}
