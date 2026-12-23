package io.kotandem.data.postgres.outbox

import io.kotandem.data.outbox.OutboxLease
import io.kotandem.data.outbox.OutboxMessage
import io.kotandem.data.outbox.OutboxStore
import io.kotandem.data.statement.SqlParameter
import io.kotandem.data.statement.SqlRow
import io.kotandem.data.transaction.Database
import io.kotandem.data.transaction.SqlSession
import kotlin.time.Clock

/**
 * Project Name: KoTandem
 * Class Name: PostgresOutboxStore
 * Description: 将事务发件箱写入 PostgreSQL，用行锁跳过已领取消息并以 lease_id/version 围栏保证竞争安全。
 *
 * 指定 [topic] 时只操作该主题，避免专用中继领取或确认其他业务的消息。默认管理全部主题。
 * 表结构由 007_outbox.sql 与 008_outbox_leases.sql 管理。消息载荷保持文本，不进入日志；调用方必须在业务事务内
 * 通过 [enqueue] 写入，投递端按 [OutboxLease] 确认并按 [OutboxMessage.id] 幂等处理。所有状态更新都在 SQL 中
 * 核对消息 ID、lease_id、version 以及当前租约尚未过期，旧租约的迟到操作不会影响新租约。
 */
class PostgresOutboxStore(private val database: Database, private val topic: String? = null) : OutboxStore {
    init {
        require(topic == null || topic.matches(Regex("[A-Za-z0-9_.:-]{1,128}")))
    }

    override suspend fun enqueue(session: SqlSession, message: OutboxMessage) {
        require(topic == null || topic == message.topic)
        val availableAt = message.availableAtMillis.takeIf { it > 0 }
            ?: Clock.System.now().toEpochMilliseconds()
        session.query(
            """
            INSERT INTO kotandem.outbox_messages
                (id, topic, payload, attempts, available_at)
            VALUES ($1, $2, $3, $4::int, to_timestamp(($5::bigint) / 1000.0))
            ON CONFLICT (id) DO NOTHING
            """.trimIndent(),
            message.id, message.topic, message.payload, message.attempts.toString(), availableAt.toString(),
        )
    }

    override suspend fun claim(nowMillis: Long, leaseUntilMillis: Long, limit: Int): List<OutboxLease> {
        require(leaseUntilMillis > nowMillis && limit in 1..1_000)
        return database.transaction {
            fetch(
                """
                WITH due AS (
                    SELECT id
                    FROM kotandem.outbox_messages
                    WHERE dead_lettered_at IS NULL
                      AND ($4::text IS NULL OR topic = $4::text)
                      AND available_at <= to_timestamp(($2::bigint) / 1000.0)
                      AND (leased_until IS NULL OR leased_until <= to_timestamp(($2::bigint) / 1000.0))
                    ORDER BY available_at, id
                    LIMIT $3::int
                    FOR UPDATE SKIP LOCKED
                )
                UPDATE kotandem.outbox_messages AS messages
                SET lease_id = gen_random_uuid()::text,
                    leased_until = to_timestamp(($1::bigint) / 1000.0),
                    version = messages.version + 1
                FROM due
                WHERE messages.id = due.id
                RETURNING messages.id, messages.topic, messages.payload, messages.attempts,
                          messages.lease_id, messages.version,
                          (extract(epoch FROM messages.available_at) * 1000)::bigint AS available_at
                """.trimIndent(),
                SqlParameter.long(leaseUntilMillis),
                SqlParameter.long(nowMillis),
                SqlParameter.int(limit),
                SqlParameter.text(topic),
            ).many(leaseColumns) { toLease(leaseUntilMillis) }
        }
    }

    override suspend fun acknowledge(lease: OutboxLease, nowMillis: Long): Boolean {
        if (lease.leaseUntilMillis <= nowMillis) return false
        return database.transaction {
            query(
                """
                DELETE FROM kotandem.outbox_messages
                WHERE id = $1
                  AND ($5::text IS NULL OR topic = $5::text)
                  AND lease_id = $2
                  AND version = $3::bigint
                  AND dead_lettered_at IS NULL
                  AND leased_until > to_timestamp(($4::bigint) / 1000.0)
                RETURNING id
                """.trimIndent(),
                lease.message.id,
                lease.leaseId,
                lease.version.toString(),
                nowMillis.toString(),
                topic,
            ).isNotEmpty()
        }
    }

    override suspend fun reschedule(lease: OutboxLease, message: OutboxMessage, nowMillis: Long): Boolean {
        if (message.id != lease.message.id || lease.leaseUntilMillis <= nowMillis) return false
        return database.transaction {
            query(
                """
                UPDATE kotandem.outbox_messages
                SET attempts = $5::int,
                    available_at = to_timestamp(($6::bigint) / 1000.0),
                    lease_id = NULL,
                    leased_until = NULL,
                    version = version + 1
                WHERE id = $1
                  AND ($7::text IS NULL OR topic = $7::text)
                  AND lease_id = $2
                  AND version = $3::bigint
                  AND dead_lettered_at IS NULL
                  AND leased_until > to_timestamp(($4::bigint) / 1000.0)
                RETURNING id
                """.trimIndent(),
                lease.message.id,
                lease.leaseId,
                lease.version.toString(),
                nowMillis.toString(),
                message.attempts.toString(),
                message.availableAtMillis.toString(),
                topic,
            ).isNotEmpty()
        }
    }

    override suspend fun deadLetter(lease: OutboxLease, nowMillis: Long): Boolean {
        if (lease.leaseUntilMillis <= nowMillis) return false
        return database.transaction {
            query(
                """
                UPDATE kotandem.outbox_messages
                SET attempts = attempts + 1,
                    lease_id = NULL,
                    leased_until = NULL,
                    version = version + 1,
                    dead_lettered_at = now()
                WHERE id = $1
                  AND ($5::text IS NULL OR topic = $5::text)
                  AND lease_id = $2
                  AND version = $3::bigint
                  AND dead_lettered_at IS NULL
                  AND leased_until > to_timestamp(($4::bigint) / 1000.0)
                RETURNING id
                """.trimIndent(),
                lease.message.id,
                lease.leaseId,
                lease.version.toString(),
                nowMillis.toString(),
                topic,
            ).isNotEmpty()
        }
    }

    override suspend fun renew(lease: OutboxLease, leaseUntilMillis: Long, nowMillis: Long): OutboxLease? {
        if (lease.leaseUntilMillis <= nowMillis || leaseUntilMillis <= nowMillis) return null
        return database.transaction {
            fetch(
                """
                UPDATE kotandem.outbox_messages
                SET lease_id = gen_random_uuid()::text,
                    leased_until = to_timestamp(($2::bigint) / 1000.0),
                    version = version + 1
                WHERE id = $1
                  AND ($6::text IS NULL OR topic = $6::text)
                  AND lease_id = $3
                  AND version = $4::bigint
                  AND dead_lettered_at IS NULL
                  AND leased_until > to_timestamp(($5::bigint) / 1000.0)
                RETURNING id, topic, payload, attempts, lease_id, version,
                          (extract(epoch FROM available_at) * 1000)::bigint AS available_at
                """.trimIndent(),
                SqlParameter.text(lease.message.id),
                SqlParameter.long(leaseUntilMillis),
                SqlParameter.text(lease.leaseId),
                SqlParameter.long(lease.version),
                SqlParameter.long(nowMillis),
                SqlParameter.text(topic),
            ).many(leaseColumns) { toLease(leaseUntilMillis) }.singleOrNull()
        }
    }

    override suspend fun requeueDeadLetter(messageId: String, nowMillis: Long): Boolean =
        database.transaction {
            query(
                """
                UPDATE kotandem.outbox_messages
                SET dead_lettered_at = NULL,
                    attempts = 0,
                    available_at = to_timestamp(($2::bigint) / 1000.0),
                    lease_id = NULL,
                    leased_until = NULL,
                    version = version + 1
                WHERE id = $1 AND dead_lettered_at IS NOT NULL
                  AND ($3::text IS NULL OR topic = $3::text)
                RETURNING id
                """.trimIndent(),
                messageId,
                nowMillis.toString(),
                topic,
            ).isNotEmpty()
        }

    private companion object {
        val leaseColumns = listOf("id", "topic", "payload", "attempts", "lease_id", "version", "available_at")
    }
}

/** 将具名查询结果映射为租约，消息字段与当前版本完整保留。 */
private fun SqlRow.toLease(leaseUntilMillis: Long): OutboxLease = OutboxLease(
    message = OutboxMessage(text("id"), text("topic"), text("payload"), int("attempts"), long("available_at")),
    leaseId = text("lease_id"),
    leaseUntilMillis = leaseUntilMillis,
    version = long("version"),
)
