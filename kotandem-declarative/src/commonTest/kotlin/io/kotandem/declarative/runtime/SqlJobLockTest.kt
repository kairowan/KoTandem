package io.kotandem.declarative.runtime

import io.kotandem.data.dialect.MySqlDialect
import io.kotandem.data.dialect.PostgresDialect
import io.kotandem.data.dialect.SqliteDialect
import io.kotandem.data.statement.SqlParameter
import io.kotandem.data.statement.SqlResult
import io.kotandem.data.transaction.Database
import io.kotandem.data.transaction.SqlSession
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: SqlJobLockTest
 * Description: 验证 SqlJobLock 的跨实例互斥获取、续期围栏、过期回收、旧租约拒绝与跨方言建表 DDL。
 */
class SqlJobLockTest {
    @Test
    fun enforcesMutualExclusionRenewalFencingAndExpiredTakeover() = runTest {
        assertTrue(SqlJobLock.createTableSql(dialect = PostgresDialect).contains("\"kotandem_job_locks\""))
        assertTrue(SqlJobLock.createTableSql(dialect = SqliteDialect).contains("TEXT PRIMARY KEY"))
        assertTrue(SqlJobLock.createTableSql(dialect = MySqlDialect).contains("`kotandem_job_locks`"))

        val db = FakeLockDatabase()
        val lock = SqlJobLock(db)

        val lease1 = assertNotNull(lock.acquire("billing.daily", nowMillis = 1_000L, leaseMillis = 5_000L))
        assertEquals(1L, lease1.version)
        assertEquals(6_000L, lease1.leaseUntilMillis)

        // 租约有效期内，其他实例立即返回 null
        assertNull(lock.acquire("billing.daily", nowMillis = 2_000L, leaseMillis = 5_000L))

        // 续期后版本递增且旧租约失效
        val lease2 = assertNotNull(lock.renew(lease1, nowMillis = 3_000L, leaseMillis = 5_000L))
        assertEquals(2L, lease2.version)
        assertEquals(8_000L, lease2.leaseUntilMillis)
        assertNull(lock.renew(lease1, nowMillis = 3_500L, leaseMillis = 5_000L))
        assertFalse(lock.release(lease1, nowMillis = 3_500L))

        // 到达过期时刻后允许新实例回收，旧持有者无法再释放或续期
        val lease3 = assertNotNull(lock.acquire("billing.daily", nowMillis = 8_000L, leaseMillis = 4_000L))
        assertEquals(3L, lease3.version)
        assertFalse(lock.release(lease2, nowMillis = 8_100L))

        // 正常释放后，下一个实例可立即获取
        assertTrue(lock.release(lease3, nowMillis = 9_000L))
        assertFalse(lock.release(lease3, nowMillis = 9_100L))
        val lease4 = assertNotNull(lock.acquire("billing.daily", nowMillis = 9_100L, leaseMillis = 4_000L))
        assertEquals(5L, lease4.version)
    }
}

/** 轻量内存锁表，验证 SqlJobLock 的实际 SQL 围栏语义。 */
private class FakeLockDatabase : Database {
    /**
     * Project Name: KoTandem
     * Class Name: LockRow
     * Description: 保存模拟分布式锁表中的单条租约记录。
     */
    private data class LockRow(
        val key: String,
        var leaseId: String,
        var version: Long,
        var leaseUntilMs: Long,
    )

    private val table = mutableMapOf<String, LockRow>()

    override suspend fun <T> transaction(block: suspend SqlSession.() -> T): T {
        val session = object : SqlSession {
            override suspend fun query(sql: String, vararg parameters: String?): List<List<String?>> = emptyList()

            override suspend fun fetch(sql: String, vararg parameters: SqlParameter): SqlResult {
                val row = table[parameters[0].encoded!!]
                return SqlResult(
                    columns = listOf("lease_id", "version", "lease_until_ms"),
                    values = if (row == null) emptyList() else listOf(listOf(row.leaseId, row.version.toString(), row.leaseUntilMs.toString())),
                )
            }

            override suspend fun execute(sql: String, vararg parameters: SqlParameter): Int {
                val normalized = sql.replace(Regex("\\s+"), " ").trim()
                return when {
                    normalized.startsWith("INSERT") -> {
                        val key = parameters[0].encoded!!
                        if (key in table) return 0
                        table[key] = LockRow(key, parameters[1].encoded!!, 1L, parameters[2].encoded!!.toLong())
                        1
                    }
                    "SET lease_until_ms =" in normalized -> {
                        val now = parameters[0].encoded!!.toLong()
                        val nextVersion = parameters[1].encoded!!.toLong()
                        val key = parameters[2].encoded!!
                        val leaseId = parameters[3].encoded!!
                        val version = parameters[4].encoded!!.toLong()
                        val checkNow = parameters[5].encoded!!.toLong()
                        val row = table[key] ?: return 0
                        if (row.leaseId == leaseId && row.version == version && row.leaseUntilMs > checkNow) {
                            row.leaseUntilMs = now
                            row.version = nextVersion
                            1
                        } else {
                            0
                        }
                    }
                    "AND lease_id =" in normalized -> {
                        val newLeaseId = parameters[0].encoded!!
                        val nextVersion = parameters[1].encoded!!.toLong()
                        val newUntil = parameters[2].encoded!!.toLong()
                        val key = parameters[3].encoded!!
                        val oldLeaseId = parameters[4].encoded!!
                        val oldVersion = parameters[5].encoded!!.toLong()
                        val now = parameters[6].encoded!!.toLong()
                        val row = table[key] ?: return 0
                        if (row.leaseId == oldLeaseId && row.version == oldVersion && row.leaseUntilMs > now) {
                            row.leaseId = newLeaseId
                            row.version = nextVersion
                            row.leaseUntilMs = newUntil
                            1
                        } else {
                            0
                        }
                    }
                    else -> {
                        val newLeaseId = parameters[0].encoded!!
                        val nextVersion = parameters[1].encoded!!.toLong()
                        val newUntil = parameters[2].encoded!!.toLong()
                        val key = parameters[3].encoded!!
                        val oldVersion = parameters[4].encoded!!.toLong()
                        val now = parameters[5].encoded!!.toLong()
                        val row = table[key] ?: return 0
                        if (row.version == oldVersion && row.leaseUntilMs <= now) {
                            row.leaseId = newLeaseId
                            row.version = nextVersion
                            row.leaseUntilMs = newUntil
                            1
                        } else {
                            0
                        }
                    }
                }
            }
        }
        return block(session)
    }

    override suspend fun close() = Unit
}
