package io.kotandem.data.mysql.connection

import io.kotandem.data.error.DatabaseUnavailable
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import kotlinx.coroutines.runBlocking
import platform.posix.getenv
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: MysqlTranslationTest
 * Description: 不连接数据库验证 MySQL 的 upsert 转写与批量插入行数计数。
 */
class MysqlTranslationTest {
    @Test
    fun conflictUpsertBecomesOnDuplicateKeyUpdate() {
        val sql = "INSERT INTO \"t\" (\"id\", \"name\") VALUES (1, 'a') " +
            "ON CONFLICT (\"id\") DO UPDATE SET \"name\" = EXCLUDED.\"name\" " +
            "WHERE \"deleted\" = FALSE"
        assertEquals(
            "INSERT INTO \"t\" (\"id\", \"name\") VALUES (1, 'a') " +
                "ON DUPLICATE KEY UPDATE \"name\" = IF(\"deleted\" = FALSE, VALUES(\"name\"), \"name\")",
            translateUpsert(sql),
        )
        val plain = "INSERT INTO \"t\" (\"id\") VALUES (1) ON CONFLICT (\"id\") DO UPDATE SET \"id\" = EXCLUDED.\"id\""
        assertEquals(
            "INSERT INTO \"t\" (\"id\") VALUES (1) ON DUPLICATE KEY UPDATE \"id\" = VALUES(\"id\")",
            translateUpsert(plain),
        )
    }

    @Test
    fun batchRowCountIgnoresNestedParenthesesAndQuotes() {
        assertEquals(2, countInsertRows("INSERT INTO t (id, name) VALUES (1, 'a,b'), (2, 'x)y')"))
        assertEquals(1, countInsertRows("INSERT INTO t (id) VALUES (1)"))
        assertEquals(-1, findKeyword("SELECT 'WHERE' FROM t", "WHERE"))
        assertEquals(15, findKeyword("SELECT 'WHERE' WHERE id = 1", "WHERE"))
    }

    @OptIn(ExperimentalForeignApi::class)
    @Test
    fun loadsConfiguredClientAndMapsRefusedConnections() = runBlocking {
        if (getenv("KOTANDEM_MYSQL") == null) return@runBlocking
        val database = mysql("127.0.0.1", "missing", "root", "", port = 1, capacity = 1)
        try {
            val failure = assertFailsWith<Throwable> {
                database.transaction { fetch("SELECT 1") }
            }
            assertTrue(failure is DatabaseUnavailable, "Expected DatabaseUnavailable: ${failure::class.simpleName}")
        } finally {
            database.close()
        }
    }
}
