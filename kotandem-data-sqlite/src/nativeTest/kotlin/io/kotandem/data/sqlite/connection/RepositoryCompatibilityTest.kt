package io.kotandem.data.sqlite.connection

import io.kotandem.test.database.RepositoryCompatibilitySuite
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Project Name: KoTandem
 * Class Name: RepositoryCompatibilityTest
 * Description: 用临时内存 SQLite 执行三数据库共享仓储兼容性套件。
 */
class RepositoryCompatibilityTest {
    @Test
    fun sharedRepositoryContract(): Unit = runBlocking {
        val database = sqlite(":memory:")
        try {
            val report = RepositoryCompatibilitySuite().run(database, "compat_sqlite")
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
