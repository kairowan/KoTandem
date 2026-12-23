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
import kotlin.test.assertFailsWith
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
            query("TRUNCATE kotandem.outbox_messages, kotandem.inbox_messages, kotandem.inbox_archive, kotandem.outbox_archive")
        }
    }

    @Test
    fun inboxRollsBackWithBusinessWriteAndDeduplicatesAcrossConsumers(): Unit = runBlocking {
        val db = postgres(info)
        try {
            prepare(db)
            val inbox = PostgresInbox(db, "profiles")
            val message = OutboxMessage("first", "user.changed", "old")
            val store = PostgresOutboxStore(db, "mail.send")
            val other = PostgresOutboxStore(db, "user.changed")
            suspend fun write() = db.transaction {
                store.enqueue(this, OutboxMessage("effect", "mail.send", "new", availableAtMillis = 1))
            }
            assertFailsWith<IllegalStateException> {
                inbox.process(message) {
                    write()
                    error("rollback")
                }
            }
            assertTrue(store.claim(1, 100, 1).isEmpty())
            val results = List(2) {
                async { PostgresInbox(db, "profiles").process(message) { write() } }
            }.awaitAll()
            assertEquals(1, results.count { it })
            assertFalse(inbox.process(message) { error("duplicate") })
            assertTrue(PostgresInbox(db, "audit").process(message) {})
            assertTrue(other.claim(1, 100, 1).isEmpty())
            val lease = store.claim(1, 100, 1).single()
            assertFalse(other.acknowledge(lease, 2))
            assertNull(other.renew(lease, 200, 2))
            assertFalse(other.reschedule(lease, lease.message, 2))
            assertFalse(other.deadLetter(lease, 2))
            assertTrue(store.deadLetter(lease, 2))
            assertFalse(other.requeueDeadLetter("effect", 3))
            assertTrue(store.requeueDeadLetter("effect", 3))
            assertTrue(store.acknowledge(store.claim(3, 100, 1).single(), 4))
        } finally {
            db.close()
        }
    }

    @Test
    fun archivesOnlyExpiredTerminalMessagesAndReportsNoPayloads(): Unit = runBlocking {
        val db = postgres(info)
        try {
            prepare(db)
            val topic = "profiles"
            val store = PostgresOutboxStore(db, topic)
            val inbox = PostgresInbox(db, "client")
            val ops = PostgresMessageMaintenance(db, topic)
            val message = OutboxMessage("expired", topic, "data", availableAtMillis = 1)
            db.transaction { store.enqueue(this, message) }
            assertTrue(inbox.process(message) {})
            assertEquals(1L, ops.statistics().due)
            val lease = store.claim(1, 100, 1).single()
            assertTrue(store.deadLetter(lease, 2))
            assertEquals(1L, ops.statistics().dead)
            val cutoff = kotlin.time.Clock.System.now().toEpochMilliseconds() + 10_000
            assertEquals(0, inbox.archiveProcessed(cutoff))
            assertEquals(0, PostgresMessageMaintenance(db, "other").archiveDeadLetters(cutoff))
            assertEquals(0, ops.archiveDeadLetters(1))
            assertEquals(1, ops.archiveDeadLetters(cutoff, 1))
            assertEquals(1, inbox.archiveProcessed(cutoff))
            assertEquals(0, inbox.archiveProcessed(cutoff))
            assertFalse(store.requeueDeadLetter("expired", 200))
            assertEquals(0L, ops.statistics().dead)
            assertEquals("data", db.transaction { query("SELECT payload FROM kotandem.outbox_archive").single().single() })
        } finally {
            db.close()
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
