package io.kotandem.data.postgres.outbox

import io.kotandem.data.outbox.Inbox
import io.kotandem.data.outbox.OutboxMessage
import io.kotandem.data.transaction.Database

/**
 * Project Name: KoTandem
 * Class Name: PostgresInbox
 * Description: 通过 010_inbox.sql 的联合主键在同一消费者的多个实例之间去重。
 *
 * 业务写入必须在同一个协程 Job 内使用同一数据库的 REQUIRED 事务。外部调用无法随数据库回滚，必须允许重复。
 * 消费者标识应在重启后保持稳定。清理记录前需确认对应消息不再可能重放。
 */
class PostgresInbox(private val database: Database, private val consumer: String) : Inbox {
    init {
        require(consumer.matches(Regex("[A-Za-z0-9_.:-]{1,128}")))
    }

    override suspend fun process(message: OutboxMessage, block: suspend () -> Unit): Boolean = database.transaction {
        val inserted = query(
            """
            INSERT INTO kotandem.inbox_messages (consumer, message_id) VALUES ($1, $2)
            ON CONFLICT (consumer, message_id) DO NOTHING RETURNING message_id
            """.trimIndent(),
            consumer, message.id,
        )
        if (inserted.isEmpty()) return@transaction false
        block()
        true
    }

    /** 仅归档已超出调用方重放期限、且本地发件箱已不再持有的收件记录。 */
    suspend fun archiveProcessed(beforeMillis: Long, limit: Int = 100): Int = database.transaction {
        require(beforeMillis > 0 && limit in 1..1000)
        query(
            """
            WITH selected AS (
              SELECT message_id FROM kotandem.inbox_messages i
              WHERE consumer = $1 AND processed_at < least(now(), to_timestamp($2::bigint / 1000.0))
                AND NOT EXISTS (SELECT 1 FROM kotandem.outbox_messages o WHERE o.id = i.message_id)
              ORDER BY processed_at, message_id LIMIT $3::int FOR UPDATE SKIP LOCKED
            ), moved AS (
              DELETE FROM kotandem.inbox_messages i USING selected s
              WHERE i.consumer = $1 AND i.message_id = s.message_id
              RETURNING i.consumer, i.message_id, i.processed_at
            )
            INSERT INTO kotandem.inbox_archive(consumer, message_id, processed_at)
              SELECT * FROM moved RETURNING message_id
            """.trimIndent(),
            consumer, beforeMillis.toString(), limit.toString(),
        ).size
    }
}
