package io.kotandem.data.mysql.connection

import io.kotandem.test.database.RepositoryCompatibilitySuite
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import kotlinx.coroutines.runBlocking
import platform.posix.getenv
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Project Name: KoTandem
 * Class Name: RepositoryCompatibilityTest
 * Description: 在 KOTANDEM_MYSQL_TEST 指定的隔离数据库中执行三数据库共享仓储兼容性套件。
 */
@OptIn(ExperimentalForeignApi::class)
class RepositoryCompatibilityTest {
    @Test
    fun sharedRepositoryContract(): Unit = runBlocking {
        if (getenv("KOTANDEM_MYSQL_TEST") == null) return@runBlocking
        val database = mysql(
            host = getenv("KOTANDEM_MYSQL_TEST_HOST")?.toKString() ?: "127.0.0.1",
            port = (getenv("KOTANDEM_MYSQL_TEST_PORT")?.toKString() ?: "13306").toInt(),
            database = getenv("KOTANDEM_MYSQL_TEST_DATABASE")?.toKString() ?: "kotandem_mysql_test",
            username = getenv("KOTANDEM_MYSQL_TEST_USER")?.toKString() ?: "kotandem",
            password = getenv("KOTANDEM_MYSQL_TEST_PASSWORD")?.toKString() ?: "kotandem_test",
            capacity = 2,
        )
        try {
            val report = RepositoryCompatibilitySuite().run(database, "mysql_compat")
            assertEquals(
                listOf(
                    "insert/findById",
                    "insertAll/updateAll/findByIds",
                    "page/list/cursorBy",
                    "updateById",
                    "optimisticLock",
                    "upsertAll",
                    "logicalDelete",
                    "transactionRollback",
                    "nestedSavepoint/requiredJoin",
                ),
                report.checks,
            )
        } finally {
            database.close()
        }
    }
}
