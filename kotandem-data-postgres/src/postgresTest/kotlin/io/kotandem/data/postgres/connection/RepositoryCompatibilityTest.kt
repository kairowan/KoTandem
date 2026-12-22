package io.kotandem.data.postgres.connection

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
 * Description: 在临时 PostgreSQL 实例的 public 隔离表上执行三数据库共享仓储兼容性套件。
 */
@OptIn(ExperimentalForeignApi::class)
class RepositoryCompatibilityTest {
    @Test
    fun sharedRepositoryContract(): Unit = runBlocking {
        val info = checkNotNull(getenv("KOTANDEM_TEST_POSTGRES")?.toKString())
        val database = postgres(info, capacity = 2)
        try {
            val report = RepositoryCompatibilitySuite().run(database, "postgres_compat", schema = "public")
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
