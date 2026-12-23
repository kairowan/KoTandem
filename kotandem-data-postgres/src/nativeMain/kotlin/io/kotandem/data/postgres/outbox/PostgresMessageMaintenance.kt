package io.kotandem.data.postgres.outbox

import io.kotandem.data.transaction.Database

/** 不返回消息载荷、标识或错误原文。 */
data class OutboxStatistics(val pending: Long, val due: Long, val leased: Long, val dead: Long, val oldestDueMillis: Long)

/** 运维操作限定主题和消费者，归档只在显式调用时执行。需要 011_message_archive.sql。 */
class PostgresMessageMaintenance(private val database: Database, private val topic: String) {
    init {
        require(topic.matches(Regex("[A-Za-z0-9_.:-]{1,128}")))
    }

    suspend fun statistics(): OutboxStatistics = database.transaction {
        val row = query(
            """
            WITH states AS (
              SELECT dead_lettered_at IS NOT NULL AS dead, leased_until > now() AS leased,
                     available_at <= now() AND (leased_until IS NULL OR leased_until <= now()) AS due,
                     available_at FROM kotandem.outbox_messages WHERE topic = $1
            )
            SELECT count(*) FILTER (WHERE NOT dead), count(*) FILTER (WHERE NOT dead AND due),
                   count(*) FILTER (WHERE NOT dead AND leased), count(*) FILTER (WHERE dead),
                   coalesce((extract(epoch FROM (now() - min(available_at) FILTER (WHERE NOT dead AND due))) * 1000)::bigint, 0)
            FROM states
            """.trimIndent(),
            topic,
        ).single().map { checkNotNull(it).toLong() }
        OutboxStatistics(row[0], row[1], row[2], row[3], row[4])
    }

    /** 与重新投递竞争同一行锁，归档失败时原消息保留。 */
    suspend fun archiveDeadLetters(beforeMillis: Long, limit: Int = 100): Int = database.transaction {
        require(beforeMillis > 0 && limit in 1..1000)
        query(
            """
            WITH selected AS (
              SELECT id FROM kotandem.outbox_messages
              WHERE topic = $1 AND dead_lettered_at < least(now(), to_timestamp($2::bigint / 1000.0))
              ORDER BY dead_lettered_at, id LIMIT $3::int FOR UPDATE SKIP LOCKED
            ), moved AS (
              DELETE FROM kotandem.outbox_messages m USING selected s WHERE m.id = s.id
              RETURNING m.id, m.topic, m.payload, m.attempts, m.version, m.created_at, m.dead_lettered_at
            )
            INSERT INTO kotandem.outbox_archive(id, topic, payload, attempts, version, created_at, dead_lettered_at)
              SELECT * FROM moved RETURNING id
            """.trimIndent(),
            topic, beforeMillis.toString(), limit.toString(),
        ).size
    }
}
