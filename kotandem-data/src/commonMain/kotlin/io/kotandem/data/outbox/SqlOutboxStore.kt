package io.kotandem.data.outbox

import io.kotandem.data.dialect.MySqlDialect
import io.kotandem.data.dialect.SqlDialect
import io.kotandem.data.statement.SqlParameter
import io.kotandem.data.transaction.Database
import io.kotandem.data.transaction.SqlSession
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Clock

private val outboxIdentifierPattern = Regex("[A-Za-z_][A-Za-z0-9_]{0,63}(\\.[A-Za-z_][A-Za-z0-9_]{0,63})?")
private val outboxTopicPattern = Regex("[A-Za-z0-9_.:-]{1,128}")

/**
 * Project Name: KoTandem
 * Class Name: SqlOutboxStore
 * Description: 基于通用 Database 与 SqlDialect 的多库持久化发件箱存储，支持 PostgreSQL、SQLite 与 MySQL。
 *
 * 使用整数毫秒时间戳与单调递增 version 乐观围栏保证并发领取与状态更新安全；事务内调用 [enqueue] 与业务写入
 * 共享提交边界。表结构可通过 [createTableSql] 在显式迁移脚本中建立。载荷文本不进入日志或异常消息。
 */
@OptIn(ExperimentalAtomicApi::class)
class SqlOutboxStore(
    private val database: Database,
    private val tableName: String = "kotandem_outbox_messages",
    private val topic: String? = null,
    private val clock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val leaseIdGenerator: () -> String = ::nextLeaseId,
) : OutboxStore {
    init {
        require(outboxIdentifierPattern.matches(tableName)) { "Invalid outbox table name" }
        require(topic == null || outboxTopicPattern.matches(topic)) { "Invalid outbox topic filter" }
    }

    private val dialect: SqlDialect get() = database.dialect
    private val quotedTable: String
        get() = tableName.split('.').joinToString(".") { dialect.quoteIdentifier(it) }

    private fun p(index: Int): String = dialect.placeholder(index)

    override suspend fun enqueue(session: SqlSession, message: OutboxMessage) {
        require(topic == null || topic == message.topic) { "Outbox message topic does not match store filter" }
        val availableAt = message.availableAtMillis.takeIf { it > 0L } ?: clock()
        val sql = when (dialect) {
            is MySqlDialect -> """
                INSERT IGNORE INTO $quotedTable
                    (id, topic, payload, attempts, available_at_ms, lease_id, leased_until_ms, version, dead_lettered_at_ms)
                VALUES (${p(1)}, ${p(2)}, ${p(3)}, ${p(4)}, ${p(5)}, NULL, NULL, 0, NULL)
            """.trimIndent()
            else -> """
                INSERT INTO $quotedTable
                    (id, topic, payload, attempts, available_at_ms, lease_id, leased_until_ms, version, dead_lettered_at_ms)
                VALUES (${p(1)}, ${p(2)}, ${p(3)}, ${p(4)}, ${p(5)}, NULL, NULL, 0, NULL)
                ON CONFLICT (id) DO NOTHING
            """.trimIndent()
        }
        session.execute(
            sql,
            SqlParameter.text(message.id),
            SqlParameter.text(message.topic),
            SqlParameter.text(message.payload),
            SqlParameter.int(message.attempts),
            SqlParameter.long(availableAt),
        )
    }

    override suspend fun claim(nowMillis: Long, leaseUntilMillis: Long, limit: Int): List<OutboxLease> {
        require(leaseUntilMillis > nowMillis && limit in 1..1_000) { "Invalid outbox claim parameters" }
        return database.transaction {
            val candidates = if (topic == null) {
                fetch(
                    """
                    SELECT id, topic, payload, attempts, available_at_ms, version
                    FROM $quotedTable
                    WHERE dead_lettered_at_ms IS NULL
                      AND available_at_ms <= ${p(1)}
                      AND (leased_until_ms IS NULL OR leased_until_ms <= ${p(2)})
                    ORDER BY available_at_ms, id
                    ${dialect.pagination(limit, 0)}
                    """.trimIndent(),
                    SqlParameter.long(nowMillis),
                    SqlParameter.long(nowMillis),
                ).many {
                    ClaimCandidate(
                        id = text("id"),
                        topic = text("topic"),
                        payload = text("payload"),
                        attempts = int("attempts"),
                        availableAtMillis = long("available_at_ms"),
                        version = long("version"),
                    )
                }
            } else {
                fetch(
                    """
                    SELECT id, topic, payload, attempts, available_at_ms, version
                    FROM $quotedTable
                    WHERE dead_lettered_at_ms IS NULL
                      AND topic = ${p(1)}
                      AND available_at_ms <= ${p(2)}
                      AND (leased_until_ms IS NULL OR leased_until_ms <= ${p(3)})
                    ORDER BY available_at_ms, id
                    ${dialect.pagination(limit, 0)}
                    """.trimIndent(),
                    SqlParameter.text(topic),
                    SqlParameter.long(nowMillis),
                    SqlParameter.long(nowMillis),
                ).many {
                    ClaimCandidate(
                        id = text("id"),
                        topic = text("topic"),
                        payload = text("payload"),
                        attempts = int("attempts"),
                        availableAtMillis = long("available_at_ms"),
                        version = long("version"),
                    )
                }
            }
            val claimed = mutableListOf<OutboxLease>()
            for (row in candidates) {
                val id = row.id
                val rowTopic = row.topic
                val payload = row.payload
                val attempts = row.attempts
                val availableAt = row.availableAtMillis
                val currentVersion = row.version
                val newLeaseId = leaseIdGenerator()
                val newVersion = currentVersion + 1L
                val updated = execute(
                    """
                    UPDATE $quotedTable
                    SET lease_id = ${p(1)},
                        leased_until_ms = ${p(2)},
                        version = ${p(3)}
                    WHERE id = ${p(4)}
                      AND version = ${p(5)}
                      AND dead_lettered_at_ms IS NULL
                      AND (leased_until_ms IS NULL OR leased_until_ms <= ${p(6)})
                    """.trimIndent(),
                    SqlParameter.text(newLeaseId),
                    SqlParameter.long(leaseUntilMillis),
                    SqlParameter.long(newVersion),
                    SqlParameter.text(id),
                    SqlParameter.long(currentVersion),
                    SqlParameter.long(nowMillis),
                )
                if (updated == 1) {
                    claimed.add(
                        OutboxLease(
                            message = OutboxMessage(
                                id = id,
                                topic = rowTopic,
                                payload = payload,
                                attempts = attempts,
                                availableAtMillis = availableAt,
                            ),
                            leaseId = newLeaseId,
                            leaseUntilMillis = leaseUntilMillis,
                            version = newVersion,
                        )
                    )
                }
            }
            claimed
        }
    }

    override suspend fun acknowledge(lease: OutboxLease, nowMillis: Long): Boolean {
        if (lease.leaseUntilMillis <= nowMillis) return false
        if (topic != null && lease.message.topic != topic) return false
        return database.transaction {
            execute(
                """
                DELETE FROM $quotedTable
                WHERE id = ${p(1)}
                  AND lease_id = ${p(2)}
                  AND version = ${p(3)}
                  AND dead_lettered_at_ms IS NULL
                  AND leased_until_ms > ${p(4)}
                """.trimIndent(),
                SqlParameter.text(lease.message.id),
                SqlParameter.text(lease.leaseId),
                SqlParameter.long(lease.version),
                SqlParameter.long(nowMillis),
            ) == 1
        }
    }

    override suspend fun reschedule(lease: OutboxLease, message: OutboxMessage, nowMillis: Long): Boolean {
        if (message.id != lease.message.id || lease.leaseUntilMillis <= nowMillis) return false
        if (topic != null && lease.message.topic != topic) return false
        return database.transaction {
            execute(
                """
                UPDATE $quotedTable
                SET attempts = ${p(1)},
                    available_at_ms = ${p(2)},
                    lease_id = NULL,
                    leased_until_ms = NULL,
                    version = ${p(3)}
                WHERE id = ${p(4)}
                  AND lease_id = ${p(5)}
                  AND version = ${p(6)}
                  AND dead_lettered_at_ms IS NULL
                  AND leased_until_ms > ${p(7)}
                """.trimIndent(),
                SqlParameter.int(message.attempts),
                SqlParameter.long(message.availableAtMillis),
                SqlParameter.long(lease.version + 1L),
                SqlParameter.text(lease.message.id),
                SqlParameter.text(lease.leaseId),
                SqlParameter.long(lease.version),
                SqlParameter.long(nowMillis),
            ) == 1
        }
    }

    override suspend fun deadLetter(lease: OutboxLease, nowMillis: Long): Boolean {
        if (lease.leaseUntilMillis <= nowMillis) return false
        if (topic != null && lease.message.topic != topic) return false
        return database.transaction {
            execute(
                """
                UPDATE $quotedTable
                SET attempts = attempts + 1,
                    dead_lettered_at_ms = ${p(1)},
                    lease_id = NULL,
                    leased_until_ms = NULL,
                    version = ${p(2)}
                WHERE id = ${p(3)}
                  AND lease_id = ${p(4)}
                  AND version = ${p(5)}
                  AND dead_lettered_at_ms IS NULL
                  AND leased_until_ms > ${p(6)}
                """.trimIndent(),
                SqlParameter.long(nowMillis),
                SqlParameter.long(lease.version + 1L),
                SqlParameter.text(lease.message.id),
                SqlParameter.text(lease.leaseId),
                SqlParameter.long(lease.version),
                SqlParameter.long(nowMillis),
            ) == 1
        }
    }

    override suspend fun renew(lease: OutboxLease, leaseUntilMillis: Long, nowMillis: Long): OutboxLease? {
        if (leaseUntilMillis <= nowMillis || lease.leaseUntilMillis <= nowMillis) return null
        if (topic != null && lease.message.topic != topic) return null
        val newLeaseId = leaseIdGenerator()
        val newVersion = lease.version + 1L
        val renewed = database.transaction {
            execute(
                """
                UPDATE $quotedTable
                SET lease_id = ${p(1)},
                    leased_until_ms = ${p(2)},
                    version = ${p(3)}
                WHERE id = ${p(4)}
                  AND lease_id = ${p(5)}
                  AND version = ${p(6)}
                  AND dead_lettered_at_ms IS NULL
                  AND leased_until_ms > ${p(7)}
                """.trimIndent(),
                SqlParameter.text(newLeaseId),
                SqlParameter.long(leaseUntilMillis),
                SqlParameter.long(newVersion),
                SqlParameter.text(lease.message.id),
                SqlParameter.text(lease.leaseId),
                SqlParameter.long(lease.version),
                SqlParameter.long(nowMillis),
            ) == 1
        }
        return if (renewed) {
            lease.copy(
                leaseId = newLeaseId,
                leaseUntilMillis = leaseUntilMillis,
                version = newVersion,
            )
        } else {
            null
        }
    }

    override suspend fun requeueDeadLetter(messageId: String, nowMillis: Long): Boolean {
        return database.transaction {
            if (topic == null) {
                execute(
                    """
                    UPDATE $quotedTable
                    SET dead_lettered_at_ms = NULL,
                        attempts = 0,
                        available_at_ms = ${p(1)},
                        lease_id = NULL,
                        leased_until_ms = NULL,
                        version = version + 1
                    WHERE id = ${p(2)}
                      AND dead_lettered_at_ms IS NOT NULL
                    """.trimIndent(),
                    SqlParameter.long(nowMillis),
                    SqlParameter.text(messageId),
                ) == 1
            } else {
                execute(
                    """
                    UPDATE $quotedTable
                    SET dead_lettered_at_ms = NULL,
                        attempts = 0,
                        available_at_ms = ${p(1)},
                        lease_id = NULL,
                        leased_until_ms = NULL,
                        version = version + 1
                    WHERE id = ${p(2)}
                      AND topic = ${p(3)}
                      AND dead_lettered_at_ms IS NOT NULL
                    """.trimIndent(),
                    SqlParameter.long(nowMillis),
                    SqlParameter.text(messageId),
                    SqlParameter.text(topic),
                ) == 1
            }
        }
    }

    /** 按死信时间倒序列出最近的死信消息，供运维控制台查看与人工重投。 */
    suspend fun listDeadLetters(limit: Int = 50): List<OutboxMessage> {
        require(limit in 1..500) { "Invalid dead-letter limit" }
        return database.transaction {
            if (topic == null) {
                fetch(
                    """
                    SELECT id, topic, payload, attempts, available_at_ms
                    FROM $quotedTable
                    WHERE dead_lettered_at_ms IS NOT NULL
                    ORDER BY dead_lettered_at_ms DESC, id
                    ${dialect.pagination(limit, 0)}
                    """.trimIndent(),
                ).many {
                    OutboxMessage(
                        id = text("id"),
                        topic = text("topic"),
                        payload = text("payload"),
                        attempts = int("attempts"),
                        availableAtMillis = long("available_at_ms"),
                    )
                }
            } else {
                fetch(
                    """
                    SELECT id, topic, payload, attempts, available_at_ms
                    FROM $quotedTable
                    WHERE dead_lettered_at_ms IS NOT NULL
                      AND topic = ${p(1)}
                    ORDER BY dead_lettered_at_ms DESC, id
                    ${dialect.pagination(limit, 0)}
                    """.trimIndent(),
                    SqlParameter.text(topic),
                ).many {
                    OutboxMessage(
                        id = text("id"),
                        topic = text("topic"),
                        payload = text("payload"),
                        attempts = int("attempts"),
                        availableAtMillis = long("available_at_ms"),
                    )
                }
            }
        }
    }

    /**
     * Project Name: KoTandem
     * Class Name: ClaimCandidate
     * Description: 保存待签发租约的发件箱候选行快照。
     */
    private data class ClaimCandidate(
        val id: String,
        val topic: String,
        val payload: String,
        val attempts: Int,
        val availableAtMillis: Long,
        val version: Long,
    )

    /**
     * Project Name: KoTandem
     * Class Name: Companion
     * Description: 提供跨 PostgreSQL、SQLite 与 MySQL 的发件箱标准建表 DDL 模板。
     */
    companion object {
        private val leaseSequence = AtomicLong(0L)

        private fun nextLeaseId(): String = "lease-${Clock.System.now().toEpochMilliseconds()}-${leaseSequence.addAndFetch(1L)}"

        /** 返回指定表名与数据库方言对应的标准建表 SQL（幂等 `IF NOT EXISTS`）。 */
        fun createTableSql(tableName: String = "kotandem_outbox_messages", dialect: SqlDialect): String {
            require(outboxIdentifierPattern.matches(tableName)) { "Invalid outbox table name" }
            val table = tableName.split('.').joinToString(".") { dialect.quoteIdentifier(it) }
            val idType = if (dialect is MySqlDialect) "VARCHAR(128)" else "TEXT"
            val topicType = if (dialect is MySqlDialect) "VARCHAR(128)" else "TEXT"
            val leaseType = if (dialect is MySqlDialect) "VARCHAR(64)" else "TEXT"
            return """
                CREATE TABLE IF NOT EXISTS $table (
                    id $idType PRIMARY KEY,
                    topic $topicType NOT NULL,
                    payload TEXT NOT NULL,
                    attempts INTEGER NOT NULL DEFAULT 0,
                    available_at_ms BIGINT NOT NULL,
                    lease_id $leaseType NULL,
                    leased_until_ms BIGINT NULL,
                    version BIGINT NOT NULL DEFAULT 0,
                    dead_lettered_at_ms BIGINT NULL
                )
            """.trimIndent()
        }
    }
}
