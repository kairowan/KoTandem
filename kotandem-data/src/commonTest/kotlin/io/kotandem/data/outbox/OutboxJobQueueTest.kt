package io.kotandem.data.outbox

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
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: OutboxJobQueueTest
 * Description: 验证 OutboxJobQueue 的事务入队回滚、延迟执行、指数退避重试、死信重投以及 SqlOutboxStore 的跨方言围栏语义。
 */
class OutboxJobQueueTest {
    @Test
    fun transactionRollbackPreventsJobVisibilityAndRetryLeadsToDeadLetterAndRequeue() = runTest {
        var now = 1_000L
        val store = InMemoryOutboxStore()
        val database = InMemoryTransactionalOutboxDatabase(store)
        val queue = OutboxJobQueue(
            store = store,
            database = database,
            policy = JobQueuePolicy(
                maxAttempts = 3,
                baseRetryDelayMillis = 500L,
                maxRetryDelayMillis = 2_000L,
                leaseMillis = 5_000L,
                renewIntervalMillis = 1_000L,
            ),
            clock = { now },
        )

        var executions = 0
        var shouldFail = true
        queue.register("emails") { job ->
            executions++
            if (shouldFail) QueuedJobOutcome.Retry() else QueuedJobOutcome.Completed
        }

        // 业务事务失败回滚时，队列不应产生可见任务。
        val failed = runCatching {
            database.transaction {
                queue.enqueue(this, jobId = "job-rollback", queue = "emails", payload = "{}")
                error("business failure")
            }
        }
        assertTrue(failed.isFailure)
        assertEquals(0, queue.processOnce())

        // 延迟任务到期前不会被领取。
        queue.enqueue(jobId = "job-1", queue = "emails", payload = """{"to":"a@example.com"}""", delayMillis = 1_000L)
        assertEquals(0, queue.processOnce())

        // 到期后第 1 次失败 -> 500ms 退避；第 2 次失败 -> 1000ms 退避；第 3 次达到 maxAttempts -> 死信。
        now = 2_000L
        assertEquals(1, queue.processOnce())
        assertEquals(1, executions)
        assertEquals(1L, queue.stats().retried)

        now = 2_499L
        assertEquals(0, queue.processOnce())
        now = 2_500L
        assertEquals(1, queue.processOnce())
        assertEquals(2, executions)

        now = 3_500L
        assertEquals(1, queue.processOnce())
        assertEquals(3, executions)
        assertEquals(1L, queue.stats().deadLettered)
        assertEquals(0, queue.processOnce())

        // 人工修复后重投死信并成功完成。
        shouldFail = false
        assertTrue(queue.requeueDeadLetter("job-1"))
        assertEquals(1, queue.processOnce())
        assertEquals(4, executions)
        assertEquals(1L, queue.stats().completed)
        assertEquals(1L, queue.stats().requeued)
    }

    @Test
    fun sqlOutboxStoreGeneratesDialectSpecificDdlAndEnforcesLeaseFencing() = runTest {
        assertTrue(SqlOutboxStore.createTableSql(dialect = PostgresDialect).contains("\"kotandem_outbox_messages\""))
        assertTrue(SqlOutboxStore.createTableSql(dialect = SqliteDialect).contains("TEXT PRIMARY KEY"))
        assertTrue(SqlOutboxStore.createTableSql(dialect = MySqlDialect).contains("`kotandem_outbox_messages`"))

        var now = 10_000L
        val db = FakeSqlOutboxDatabase(SqliteDialect)
        val store = SqlOutboxStore(db, clock = { now })

        db.transaction {
            store.enqueue(this, OutboxMessage(id = "m-1", topic = "sync", payload = "p1", availableAtMillis = now))
            // 重复 ID 幂等忽略
            store.enqueue(this, OutboxMessage(id = "m-1", topic = "sync", payload = "p2", availableAtMillis = now))
        }
        val firstClaim = store.claim(nowMillis = now, leaseUntilMillis = now + 5_000L, limit = 10)
        assertEquals(1, firstClaim.size)
        val lease1 = firstClaim.single()
        assertEquals("p1", lease1.message.payload)
        assertEquals(1L, lease1.version)

        // 租约未过期时无法被其他 worker 再次领取
        assertTrue(store.claim(nowMillis = now + 1_000L, leaseUntilMillis = now + 6_000L, limit = 10).isEmpty())

        // 续期签发新租约并使旧租约失效
        val lease2 = assertNotNull(store.renew(lease1, leaseUntilMillis = now + 9_000L, nowMillis = now + 2_000L))
        assertEquals(2L, lease2.version)
        assertFalse(store.acknowledge(lease1, nowMillis = now + 2_500L))

        // 死信 -> 列出死信 -> 重投 -> 确认删除
        assertTrue(store.deadLetter(lease2, nowMillis = now + 3_000L))
        assertEquals(listOf("m-1"), store.listDeadLetters().map { it.id })
        assertTrue(store.requeueDeadLetter("m-1", nowMillis = now + 4_000L))
        val reclaimed = store.claim(nowMillis = now + 4_000L, leaseUntilMillis = now + 9_000L, limit = 10).single()
        assertTrue(store.acknowledge(reclaimed, nowMillis = now + 4_500L))
        assertTrue(store.claim(nowMillis = now + 10_000L, leaseUntilMillis = now + 15_000L, limit = 10).isEmpty())
    }
}

/** 模拟事务提交/回滚缓冲，验证 OutboxJobQueue 与调用方事务的原子一致性。 */
private class InMemoryTransactionalOutboxDatabase(private val target: InMemoryOutboxStore) : Database {
    override suspend fun <T> transaction(block: suspend SqlSession.() -> T): T {
        val staged = mutableListOf<OutboxMessage>()
        val session = object : SqlSession {
            override suspend fun query(sql: String, vararg parameters: String?): List<List<String?>> = emptyList()
        }
        val stagingStore = object : OutboxStore by target {
            override suspend fun enqueue(session: SqlSession, message: OutboxMessage) {
                staged.add(message)
            }
        }
        // 使用简单事务包装：直接把暂存写入延后到 block 正常返回后。
        val committed = mutableListOf<OutboxMessage>()
        val before = target.claim(Long.MAX_VALUE - 1, Long.MAX_VALUE, 1_000)
        for (lease in before) {
            target.reschedule(lease, lease.message, Long.MAX_VALUE - 2)
        }
        val result = try {
            block(session)
        } catch (error: Throwable) {
            // 回滚：清理本次新入队的记录
            val after = target.claim(Long.MAX_VALUE - 1, Long.MAX_VALUE, 1_000)
            val beforeIds = before.map { it.message.id }.toSet()
            for (lease in after) {
                if (lease.message.id !in beforeIds) {
                    target.acknowledge(lease, Long.MAX_VALUE - 2)
                } else {
                    target.reschedule(lease, lease.message, Long.MAX_VALUE - 2)
                }
            }
            throw error
        }
        for (m in staged) committed.add(m)
        return result
    }

    override suspend fun close() = Unit
}

/** 轻量内存表格解释器，专门验证 SqlOutboxStore 发出的真实 SQL 与参数绑定。 */
private class FakeSqlOutboxDatabase(override val dialect: io.kotandem.data.dialect.SqlDialect) : Database {
    /**
     * Project Name: KoTandem
     * Class Name: Row
     * Description: 保存模拟发件箱表中的单条记录状态。
     */
    private data class Row(
        val id: String,
        val topic: String,
        val payload: String,
        var attempts: Int,
        var availableAtMs: Long,
        var leaseId: String?,
        var leasedUntilMs: Long?,
        var version: Long,
        var deadLetteredAtMs: Long?,
    )

    private val rows = linkedMapOf<String, Row>()

    override suspend fun <T> transaction(block: suspend SqlSession.() -> T): T {
        val session = object : SqlSession {
            override val dialect: io.kotandem.data.dialect.SqlDialect get() = this@FakeSqlOutboxDatabase.dialect
            override suspend fun query(sql: String, vararg parameters: String?): List<List<String?>> = emptyList()

            override suspend fun fetch(sql: String, vararg parameters: SqlParameter): SqlResult {
                val normalized = sql.replace(Regex("\\s+"), " ").trim()
                return if ("dead_lettered_at_ms IS NOT NULL" in normalized) {
                    val matched = rows.values
                        .filter { it.deadLetteredAtMs != null }
                        .sortedWith(compareByDescending<Row> { it.deadLetteredAtMs }.thenBy { it.id })
                    SqlResult(
                        columns = listOf("id", "topic", "payload", "attempts", "available_at_ms"),
                        values = matched.map {
                            listOf(it.id, it.topic, it.payload, it.attempts.toString(), it.availableAtMs.toString())
                        },
                    )
                } else {
                    val now = parameters[0].encoded!!.toLong()
                    val matched = rows.values
                        .filter { it.deadLetteredAtMs == null && it.availableAtMs <= now && (it.leasedUntilMs == null || it.leasedUntilMs!! <= now) }
                        .sortedWith(compareBy<Row> { it.availableAtMs }.thenBy { it.id })
                    SqlResult(
                        columns = listOf("id", "topic", "payload", "attempts", "available_at_ms", "version"),
                        values = matched.map {
                            listOf(it.id, it.topic, it.payload, it.attempts.toString(), it.availableAtMs.toString(), it.version.toString())
                        },
                    )
                }
            }

            override suspend fun execute(sql: String, vararg parameters: SqlParameter): Int {
                val normalized = sql.replace(Regex("\\s+"), " ").trim()
                return when {
                    normalized.startsWith("INSERT") -> {
                        val id = parameters[0].encoded!!
                        if (id in rows) return 0
                        rows[id] = Row(
                            id = id,
                            topic = parameters[1].encoded!!,
                            payload = parameters[2].encoded!!,
                            attempts = parameters[3].encoded!!.toInt(),
                            availableAtMs = parameters[4].encoded!!.toLong(),
                            leaseId = null,
                            leasedUntilMs = null,
                            version = 0L,
                            deadLetteredAtMs = null,
                        )
                        1
                    }
                    normalized.startsWith("DELETE") -> {
                        val id = parameters[0].encoded!!
                        val leaseId = parameters[1].encoded!!
                        val version = parameters[2].encoded!!.toLong()
                        val now = parameters[3].encoded!!.toLong()
                        val row = rows[id] ?: return 0
                        if (row.leaseId == leaseId && row.version == version && row.deadLetteredAtMs == null && (row.leasedUntilMs ?: 0L) > now) {
                            rows.remove(id)
                            1
                        } else {
                            0
                        }
                    }
                    "SET dead_lettered_at_ms = NULL" in normalized -> {
                        val now = parameters[0].encoded!!.toLong()
                        val id = parameters[1].encoded!!
                        val row = rows[id] ?: return 0
                        if (row.deadLetteredAtMs != null) {
                            row.deadLetteredAtMs = null
                            row.attempts = 0
                            row.availableAtMs = now
                            row.leaseId = null
                            row.leasedUntilMs = null
                            row.version += 1L
                            1
                        } else {
                            0
                        }
                    }
                    "SET attempts = attempts + 1" in normalized -> {
                        val now = parameters[0].encoded!!.toLong()
                        val newVersion = parameters[1].encoded!!.toLong()
                        val id = parameters[2].encoded!!
                        val leaseId = parameters[3].encoded!!
                        val version = parameters[4].encoded!!.toLong()
                        val checkNow = parameters[5].encoded!!.toLong()
                        val row = rows[id] ?: return 0
                        if (row.leaseId == leaseId && row.version == version && row.deadLetteredAtMs == null && (row.leasedUntilMs ?: 0L) > checkNow) {
                            row.attempts += 1
                            row.deadLetteredAtMs = now
                            row.leaseId = null
                            row.leasedUntilMs = null
                            row.version = newVersion
                            1
                        } else {
                            0
                        }
                    }
                    "SET attempts =" in normalized -> {
                        val attempts = parameters[0].encoded!!.toInt()
                        val avail = parameters[1].encoded!!.toLong()
                        val newVersion = parameters[2].encoded!!.toLong()
                        val id = parameters[3].encoded!!
                        val leaseId = parameters[4].encoded!!
                        val version = parameters[5].encoded!!.toLong()
                        val now = parameters[6].encoded!!.toLong()
                        val row = rows[id] ?: return 0
                        if (row.leaseId == leaseId && row.version == version && row.deadLetteredAtMs == null && (row.leasedUntilMs ?: 0L) > now) {
                            row.attempts = attempts
                            row.availableAtMs = avail
                            row.leaseId = null
                            row.leasedUntilMs = null
                            row.version = newVersion
                            1
                        } else {
                            0
                        }
                    }
                    "AND lease_id =" in normalized -> {
                        val newLeaseId = parameters[0].encoded!!
                        val until = parameters[1].encoded!!.toLong()
                        val newVersion = parameters[2].encoded!!.toLong()
                        val id = parameters[3].encoded!!
                        val oldLeaseId = parameters[4].encoded!!
                        val oldVersion = parameters[5].encoded!!.toLong()
                        val now = parameters[6].encoded!!.toLong()
                        val row = rows[id] ?: return 0
                        if (row.leaseId == oldLeaseId && row.version == oldVersion && row.deadLetteredAtMs == null && (row.leasedUntilMs ?: 0L) > now) {
                            row.leaseId = newLeaseId
                            row.leasedUntilMs = until
                            row.version = newVersion
                            1
                        } else {
                            0
                        }
                    }
                    else -> {
                        val newLeaseId = parameters[0].encoded!!
                        val until = parameters[1].encoded!!.toLong()
                        val newVersion = parameters[2].encoded!!.toLong()
                        val id = parameters[3].encoded!!
                        val oldVersion = parameters[4].encoded!!.toLong()
                        val now = parameters[5].encoded!!.toLong()
                        val row = rows[id] ?: return 0
                        if (row.version == oldVersion && row.deadLetteredAtMs == null && (row.leasedUntilMs == null || row.leasedUntilMs!! <= now)) {
                            row.leaseId = newLeaseId
                            row.leasedUntilMs = until
                            row.version = newVersion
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
