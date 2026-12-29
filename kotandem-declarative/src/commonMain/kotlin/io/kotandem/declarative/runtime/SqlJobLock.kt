package io.kotandem.declarative.runtime

import io.kotandem.data.dialect.MySqlDialect
import io.kotandem.data.dialect.SqlDialect
import io.kotandem.data.statement.SqlParameter
import io.kotandem.data.transaction.Database
import io.kotandem.scheduler.job.JobLease
import io.kotandem.scheduler.job.JobLock
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Clock

private val lockTablePattern = Regex("[A-Za-z_][A-Za-z0-9_]{0,63}(\\.[A-Za-z_][A-Za-z0-9_]{0,63})?")

/**
 * Project Name: KoTandem
 * Class Name: SqlJobLock
 * Description: 基于通用 Database 与 SqlDialect 的跨实例定时任务分布式互斥锁，实现 JobLock 租约围栏语义。
 *
 * 支持 PostgreSQL、SQLite 与 MySQL：通过单调递增 version 与唯一 lease_id 保证过期回收后旧持有者的迟到续租
 * 或释放操作全部被拒绝且无副作用。表结构可通过 [createTableSql] 在显式迁移中创建。
 */
@OptIn(ExperimentalAtomicApi::class)
class SqlJobLock(
    private val database: Database,
    private val tableName: String = "kotandem_job_locks",
    private val leaseIdGenerator: () -> String = ::nextLockLeaseId,
) : JobLock {
    init {
        require(lockTablePattern.matches(tableName)) { "Invalid job lock table name" }
    }

    private val dialect: SqlDialect get() = database.dialect
    private val quotedTable: String
        get() = tableName.split('.').joinToString(".") { dialect.quoteIdentifier(it) }

    private fun p(index: Int): String = dialect.placeholder(index)

    override suspend fun acquire(key: String, nowMillis: Long, leaseMillis: Long): JobLease? {
        require(key.isNotBlank() && key.length <= 128) { "Invalid job lock key" }
        require(leaseMillis > 0L) { "Invalid job lease duration" }
        val leaseUntil = nowMillis + leaseMillis
        val newLeaseId = leaseIdGenerator()
        return database.transaction {
            val existing = fetch(
                """
                SELECT lease_id, version, lease_until_ms
                FROM $quotedTable
                WHERE lock_key = ${p(1)}
                """.trimIndent(),
                SqlParameter.text(key),
            ).oneOrNull { ExistingLease(long("version"), long("lease_until_ms")) }
            if (existing == null) {
                val sql = when (dialect) {
                    is MySqlDialect -> """
                        INSERT IGNORE INTO $quotedTable (lock_key, lease_id, version, lease_until_ms)
                        VALUES (${p(1)}, ${p(2)}, 1, ${p(3)})
                    """.trimIndent()
                    else -> """
                        INSERT INTO $quotedTable (lock_key, lease_id, version, lease_until_ms)
                        VALUES (${p(1)}, ${p(2)}, 1, ${p(3)})
                        ON CONFLICT (lock_key) DO NOTHING
                    """.trimIndent()
                }
                val inserted = execute(
                    sql,
                    SqlParameter.text(key),
                    SqlParameter.text(newLeaseId),
                    SqlParameter.long(leaseUntil),
                )
                if (inserted == 1) {
                    JobLease(key = key, leaseId = newLeaseId, version = 1L, leaseUntilMillis = leaseUntil)
                } else {
                    null
                }
            } else {
                val currentUntil = existing.leaseUntilMillis
                if (nowMillis < currentUntil) return@transaction null
                val currentVersion = existing.version
                val nextVersion = currentVersion + 1L
                val updated = execute(
                    """
                    UPDATE $quotedTable
                    SET lease_id = ${p(1)},
                        version = ${p(2)},
                        lease_until_ms = ${p(3)}
                    WHERE lock_key = ${p(4)}
                      AND version = ${p(5)}
                      AND lease_until_ms <= ${p(6)}
                    """.trimIndent(),
                    SqlParameter.text(newLeaseId),
                    SqlParameter.long(nextVersion),
                    SqlParameter.long(leaseUntil),
                    SqlParameter.text(key),
                    SqlParameter.long(currentVersion),
                    SqlParameter.long(nowMillis),
                )
                if (updated == 1) {
                    JobLease(key = key, leaseId = newLeaseId, version = nextVersion, leaseUntilMillis = leaseUntil)
                } else {
                    null
                }
            }
        }
    }

    override suspend fun renew(lease: JobLease, nowMillis: Long, leaseMillis: Long): JobLease? {
        require(leaseMillis > 0L) { "Invalid job lease duration" }
        if (nowMillis >= lease.leaseUntilMillis) return null
        val newLeaseUntil = nowMillis + leaseMillis
        val newLeaseId = leaseIdGenerator()
        val nextVersion = lease.version + 1L
        val updated = database.transaction {
            execute(
                """
                UPDATE $quotedTable
                SET lease_id = ${p(1)},
                    version = ${p(2)},
                    lease_until_ms = ${p(3)}
                WHERE lock_key = ${p(4)}
                  AND lease_id = ${p(5)}
                  AND version = ${p(6)}
                  AND lease_until_ms > ${p(7)}
                """.trimIndent(),
                SqlParameter.text(newLeaseId),
                SqlParameter.long(nextVersion),
                SqlParameter.long(newLeaseUntil),
                SqlParameter.text(lease.key),
                SqlParameter.text(lease.leaseId),
                SqlParameter.long(lease.version),
                SqlParameter.long(nowMillis),
            ) == 1
        }
        return if (updated) {
            JobLease(
                key = lease.key,
                leaseId = newLeaseId,
                version = nextVersion,
                leaseUntilMillis = newLeaseUntil,
            )
        } else {
            null
        }
    }

    override suspend fun release(lease: JobLease, nowMillis: Long): Boolean {
        if (nowMillis >= lease.leaseUntilMillis) return false
        return database.transaction {
            execute(
                """
                UPDATE $quotedTable
                SET lease_until_ms = ${p(1)},
                    version = ${p(2)}
                WHERE lock_key = ${p(3)}
                  AND lease_id = ${p(4)}
                  AND version = ${p(5)}
                  AND lease_until_ms > ${p(6)}
                """.trimIndent(),
                SqlParameter.long(nowMillis),
                SqlParameter.long(lease.version + 1L),
                SqlParameter.text(lease.key),
                SqlParameter.text(lease.leaseId),
                SqlParameter.long(lease.version),
                SqlParameter.long(nowMillis),
            ) == 1
        }
    }

    /**
     * Project Name: KoTandem
     * Class Name: ExistingLease
     * Description: 保存分布式锁表查询返回的当前版本与租约到期时间。
     */
    private data class ExistingLease(
        val version: Long,
        val leaseUntilMillis: Long,
    )

    /**
     * Project Name: KoTandem
     * Class Name: Companion
     * Description: 提供跨 PostgreSQL、SQLite 与 MySQL 的分布式锁建表 DDL 模板。
     */
    companion object {
        private val sequence = AtomicLong(0L)

        private fun nextLockLeaseId(): String = "lock-${Clock.System.now().toEpochMilliseconds()}-${sequence.addAndFetch(1L)}"

        /** 返回指定表名与数据库方言对应的标准建表 SQL（幂等 `IF NOT EXISTS`）。 */
        fun createTableSql(tableName: String = "kotandem_job_locks", dialect: SqlDialect): String {
            require(lockTablePattern.matches(tableName)) { "Invalid job lock table name" }
            val table = tableName.split('.').joinToString(".") { dialect.quoteIdentifier(it) }
            val keyType = if (dialect is MySqlDialect) "VARCHAR(128)" else "TEXT"
            val leaseType = if (dialect is MySqlDialect) "VARCHAR(64)" else "TEXT"
            return """
                CREATE TABLE IF NOT EXISTS $table (
                    lock_key $keyType PRIMARY KEY,
                    lease_id $leaseType NOT NULL,
                    version BIGINT NOT NULL DEFAULT 0,
                    lease_until_ms BIGINT NOT NULL
                )
            """.trimIndent()
        }
    }
}
