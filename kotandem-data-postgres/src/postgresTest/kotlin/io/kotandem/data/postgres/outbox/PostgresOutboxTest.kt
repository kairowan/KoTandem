package io.kotandem.data.postgres.outbox

import io.kotandem.data.outbox.OutboxMessage
import io.kotandem.data.postgres.connection.postgres
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import platform.posix.getenv
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: PostgresOutboxTest
 * Description: 在隔离的 PostgreSQL 中验证事务发件箱的原子写入、竞争领取、租约围栏、重试和死信重投。
 */
@OptIn(ExperimentalForeignApi::class)
class PostgresOutboxTest {
    private val info = checkNotNull(getenv("KOTANDEM_TEST_POSTGRES")?.toKString())

    private suspend fun prepare(db: io.kotandem.data.transaction.Database) {
        db.transaction {
            query("CREATE SCHEMA IF NOT EXISTS kotandem")
            query("DROP TABLE IF EXISTS kotandem.outbox_messages")
            query(
                """
                CREATE TABLE kotandem.outbox_messages (
                    id text PRIMARY KEY CHECK (char_length(id) BETWEEN 1 AND 128),
                    topic text NOT NULL CHECK (char_length(topic) BETWEEN 1 AND 128),
                    payload text NOT NULL,
                    attempts integer NOT NULL DEFAULT 0 CHECK (attempts >= 0),
                    available_at timestamptz NOT NULL DEFAULT now(),
                    leased_until timestamptz,
                    created_at timestamptz NOT NULL DEFAULT now(),
                    dead_lettered_at timestamptz,
                    lease_id text CHECK (lease_id IS NULL OR char_length(lease_id) BETWEEN 1 AND 64),
                    version bigint NOT NULL DEFAULT 0 CHECK (version >= 0)
                )
                """.trimIndent(),
            )
        }
    }

    @Test
    fun enqueueCommitRollbackAndConcurrentClaimsAreSafe(): Unit = runBlocking {
        val db = postgres(info)
        try {
            prepare(db)
            val store = PostgresOutboxStore(db)
            db.transaction {
                store.enqueue(this, OutboxMessage("committed", "user.changed", "payload-1", availableAtMillis = 1_000))
            }
            runCatching {
                db.transaction {
                    store.enqueue(this, OutboxMessage("rolled-back", "user.changed", "payload-2", availableAtMillis = 1_000))
                    error("rollback")
                }
            }
            val claims = List(2) {
                async { store.claim(nowMillis = 1_000, leaseUntilMillis = 2_000, limit = 10) }
            }.awaitAll()
            val leases = claims.flatten()
            assertEquals(listOf("committed"), leases.map { it.message.id })
            val first = leases.single()
            assertEquals(1L, first.version)
            assertTrue(first.leaseId.isNotBlank())
            assertEquals(emptyList(), store.claim(nowMillis = 1_500, leaseUntilMillis = 2_500, limit = 10))
            assertFalse(store.acknowledge(first, 2_000))
            assertFalse(store.deadLetter(first, 2_000))
            val again = store.claim(nowMillis = 2_000, leaseUntilMillis = 3_000, limit = 10).single()
            assertEquals("committed", again.message.id)
            assertEquals(0, again.message.attempts)
            assertEquals(first.version + 1, again.version)
            assertNotEquals(first.leaseId, again.leaseId)
            assertFalse(store.acknowledge(first, 2_000))
            assertFalse(store.reschedule(first, first.message.copy(attempts = 1, availableAtMillis = 2_500), 2_000))
            assertFalse(store.deadLetter(first, 2_000))
            assertNull(store.renew(first, 4_000, 2_000))
            assertTrue(store.acknowledge(again, 2_500))
            assertNull(store.claim(nowMillis = 3_100, leaseUntilMillis = 4_000, limit = 10).singleOrNull())
        } finally {
            db.close()
        }
    }

    @Test
    fun renewRotatesTheLeaseAndOldLeasesCannotMutate(): Unit = runBlocking {
        val db = postgres(info)
        try {
            prepare(db)
            val store = PostgresOutboxStore(db)
            db.transaction {
                store.enqueue(this, OutboxMessage("renew", "mail.send", "payload", availableAtMillis = 10))
            }
            val original = store.claim(nowMillis = 10, leaseUntilMillis = 20, limit = 10).single()
            assertNull(store.renew(original, 15, 20))
            val renewed = assertNotNull(store.renew(original, 100, 15))
            assertNotEquals(original.leaseId, renewed.leaseId)
            assertEquals(original.version + 1, renewed.version)
            assertEquals(100, renewed.leaseUntilMillis)
            assertEquals(emptyList(), store.claim(nowMillis = 50, leaseUntilMillis = 60, limit = 10))
            assertFalse(store.acknowledge(original, 16))
            assertFalse(store.reschedule(original, original.message.copy(attempts = 1, availableAtMillis = 20), 16))
            assertFalse(store.deadLetter(original, 16))
            assertNull(store.renew(original, 200, 16))
            assertTrue(store.acknowledge(renewed, 90))
            assertNull(store.claim(nowMillis = 110, leaseUntilMillis = 120, limit = 10).singleOrNull())
        } finally {
            db.close()
        }
    }

    @Test
    fun rescheduleDeadLetterAndRequeueResetTheLease(): Unit = runBlocking {
        val db = postgres(info)
        try {
            prepare(db)
            val store = PostgresOutboxStore(db)
            db.transaction {
                store.enqueue(this, OutboxMessage("retry", "mail.send", "payload", availableAtMillis = 10))
                store.enqueue(this, OutboxMessage("dead", "mail.send", "payload", availableAtMillis = 10))
            }
            val claimed = store.claim(nowMillis = 10, leaseUntilMillis = 20, limit = 10)
            assertEquals(setOf("retry", "dead"), claimed.map { it.message.id }.toSet())
            val retry = claimed.single { it.message.id == "retry" }
            val dead = claimed.single { it.message.id == "dead" }
            assertTrue(store.reschedule(retry, retry.message.copy(attempts = 2, availableAtMillis = 30), 10))
            assertFalse(store.reschedule(retry, retry.message.copy(attempts = 9, availableAtMillis = 30), 11))
            assertTrue(store.deadLetter(dead, 10))
            assertFalse(store.deadLetter(dead, 11))
            assertEquals(emptyList(), store.claim(nowMillis = 20, leaseUntilMillis = 30, limit = 10))
            val retried = store.claim(nowMillis = 30, leaseUntilMillis = 40, limit = 10).single()
            assertEquals("retry", retried.message.id)
            assertEquals(2, retried.message.attempts)
            assertTrue(store.deadLetter(retried, 35))
            val deadRows = db.transaction {
                fetch("SELECT id, attempts FROM kotandem.outbox_messages WHERE dead_lettered_at IS NOT NULL ORDER BY id")
                    .many(listOf("id", "attempts")) { text("id") to int("attempts") }
            }
            assertEquals(listOf("dead" to 1, "retry" to 3), deadRows)
            assertEquals(emptyList(), store.claim(nowMillis = 40, leaseUntilMillis = 50, limit = 10))
            assertTrue(store.requeueDeadLetter("dead", 100))
            assertFalse(store.requeueDeadLetter("dead", 100))
            assertFalse(store.requeueDeadLetter("missing", 100))
            val requeued = store.claim(nowMillis = 100, leaseUntilMillis = 200, limit = 10).single()
            assertEquals("dead", requeued.message.id)
            assertEquals(0, requeued.message.attempts)
            assertTrue(requeued.version > dead.version)
            assertNotEquals(dead.leaseId, requeued.leaseId)
            assertFalse(store.acknowledge(dead, 100))
            assertFalse(store.requeueDeadLetter("dead", 110))
            assertTrue(store.acknowledge(requeued, 150))
            assertNull(store.claim(nowMillis = 210, leaseUntilMillis = 220, limit = 10).singleOrNull())
        } finally {
            db.close()
        }
    }
}
