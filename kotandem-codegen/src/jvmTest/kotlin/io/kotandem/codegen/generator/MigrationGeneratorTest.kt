package io.kotandem.codegen.generator

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: MigrationGeneratorTest
 * Description: 校验版本脚本的分句边界、摘要稳定性及不允许的事务命令。
 */
class MigrationGeneratorTest {
    @Test
    fun keepsFunctionBodiesAndIgnoresCommentDelimiters() {
        val function = "CREATE FUNCTION demo.notify() RETURNS void AS \$fn\$ BEGIN PERFORM 'a;b'; END; \$fn\$ LANGUAGE plpgsql"
        val insert = """INSERT INTO demo.events ("value;") VALUES ('a;''b')"""
        val sql = "-- ;\nBEGIN; /* ; /* ; */ */ $function; $insert; COMMIT; -- end"
        assertEquals(listOf(function, insert), migrationStatements(sql))
    }

    @Test
    fun ordersAndFingerprintsEveryScript() {
        val first = "BEGIN;\nCREATE TABLE demo.events(id integer);\nCOMMIT;"
        val second = "BEGIN; INSERT INTO demo.events VALUES (1); COMMIT;"
        fun render(sql: String) = renderMigrations("demo.migration", mapOf("002_seed.sql" to second, "001_schema.sql" to sql))
        val result = render(first)
        assertEquals(result, render(first.replace("\n", "\r\n")))
        assertNotEquals(result, render(first.replace("integer", "bigint")))
        assertContains(result, "Migration(1, \"schema\",")
        assertTrue(result.indexOf("Migration(2, \"seed\",") > result.indexOf("Migration(1,"))
        for (file in listOf("001_duplicate.sql", "000_zero.sql", "seed.sql")) {
            assertFailsWith<IllegalArgumentException> {
                renderMigrations("demo.migration", mapOf("001_schema.sql" to first, file to second))
            }
        }
    }

    @Test
    fun refusesIncompleteAndNestedTransactions() {
        for (script in listOf("BEGIN; COMMIT;", "BEGIN; CREATE TABLE t(id int);", "BEGIN; COMMIT; COMMIT;",
            "BEGIN; /* hidden */ ROLLBACK; COMMIT;", "BEGIN; INSERT INTO a VALUES ('broken); COMMIT;",
            "BEGIN; ALTER TABLE t ADD id int; START TRANSACTION; COMMIT;")) {
            assertFailsWith<IllegalArgumentException> { migrationStatements(script) }
        }
    }
}
