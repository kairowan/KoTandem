package io.kotandem.app.backend.persistence

import io.kotandem.core.logging.DatabaseOutcome
import io.kotandem.core.logging.EventSink
import io.kotandem.core.logging.RuntimeEvent
import io.kotandem.core.logging.SqlCall
import io.kotandem.core.logging.SqlFinished
import io.kotandem.core.logging.SqlOperation
import io.kotandem.core.logging.TransactionFinished
import io.kotandem.core.logging.TransactionStatus
import io.kotandem.data.pool.ConnectionPool
import io.kotandem.data.error.CommitResultUnknown
import io.kotandem.data.error.ConnectionAcquireTimeout
import io.kotandem.data.error.TransactionTimeout
import io.kotandem.data.statement.SqlInterceptor
import io.kotandem.data.statement.SqlResult
import io.kotandem.data.statement.SqlTelemetry
import io.kotandem.data.transaction.PrimaryKeyRead
import io.kotandem.data.transaction.Propagation
import io.kotandem.data.transaction.SavepointConnection
import io.kotandem.data.transaction.SingleReadConnection
import io.kotandem.monitoring.lifecycle.Monitoring
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.TestTimeSource

/**
 * Project Name: KoTandem
 * Class Name: DatabaseTelemetryTest
 * Description: 验证生成仓储、驱动、连接池与监控插件之间的耗时、事务关联和脱敏边界。
 */
class DatabaseTelemetryTest {
    private val clock = TestTimeSource()
    private val events = mutableListOf<RuntimeEvent>()

    private fun driver(fail: String = "") = object : SavepointConnection, SingleReadConnection {
        override fun begin() { check(fail != "begin") }
        override fun commit() { check(fail != "commit") }
        override fun rollback() { check(fail != "rollback") }
        override fun savepoint(depth: Int) {}
        override fun release(depth: Int) {}
        override fun rollbackTo(depth: Int) {}
        override fun close() {}
        override fun query(sql: String, parameters: List<String?>): List<List<String?>> {
            clock += 1000.microseconds
            if (fail == "query") error("private driver error")
            if (fail == "cancel") throw CancellationException("private cancellation")
            return emptyList()
        }
        override fun fetch(sql: String, parameters: List<String?>): SqlResult {
            clock += 999.microseconds
            return SqlResult(listOf("id", "username", "avatar"), listOf(listOf("private-id", "private-name", null)))
        }
        override fun readById(read: PrimaryKeyRead<*>): SqlResult = fetch(read.sql, listOf(read.parameter().encoded))
    }

    @Test
    fun interceptsEveryPathOnceWithoutExposingValuesOrChangingResults() = runTest {
        val monitor = Monitoring(this) {}
        val order = mutableListOf<String>()
        fun hook(name: String) = object : SqlInterceptor {
            override fun before(call: SqlCall) {
                order.add("before $name")
                if (name == "a") error("private hook failure")
            }
            override fun after(event: SqlFinished) {
                order.add("after $name")
                if (name == "b") error("private hook failure")
            }
        }
        val sink = EventSink {
            events.add(it)
            monitor.record(it)
        }
        val telemetry = SqlTelemetry(sink, slowQueryMillis = 1, interceptors = listOf(hook("a"), hook("b")))
        val db = ConnectionPool(1, StandardTestDispatcher(testScheduler), clock = clock, telemetry = telemetry) { driver() }
        try {
            val records = GeneratedUserRecords(db)
            assertEquals("private-name", records.findById("private-id")?.username)
            db.transaction {
                records.findById("private-id")
                query("  sElEcT 'private_literal', $1, $2", "private_value", null)
            }
        } finally {
            db.close()
        }
        val sql = events.filterIsInstance<SqlFinished>()
        assertEquals(List(3) { listOf("before a", "before b", "after b", "after a") }.flatten(), order)
        assertEquals(listOf(999L, 999L, 1000L), sql.map { it.durationMicros })
        assertEquals(listOf(false, false, true), sql.map { it.slow })
        assertEquals(listOf(false, false, true), sql.map { it.log })
        assertTrue(sql.all { it.call.operation == SqlOperation.SELECT })
        assertEquals(listOf(1, 1, 2), sql.map { it.call.parameterCount })
        assertNull(sql.first().call.transactionId)
        val tx = events.filterIsInstance<TransactionFinished>().single()
        assertFalse(tx.log)
        assertTrue(sql.drop(1).all { it.call.transactionId == tx.transactionId })
        assertFalse("private" in events.toString())
        val metrics = checkNotNull(monitor.snapshot().database)
        assertEquals(2998L, metrics.durationMicros)
        assertEquals(1000L, metrics.maxMicros)
        assertEquals(6L, metrics.interceptorFailures)
        assertEquals(1L, metrics.commits)
    }

    @Test
    fun tracksPhysicalTransactionsAndSavepointsSeparately() = runTest {
        val telemetry = SqlTelemetry(EventSink { events.add(it) }, slowQueryMillis = 0, traceTransactions = true)
        val db = ConnectionPool(2, StandardTestDispatcher(testScheduler), clock = clock, telemetry = telemetry) { driver() }
        try {
            db.transaction {
                db.transaction { query("SELECT 1") }
                db.transaction(Propagation.NESTED) { query("SELECT 2") }
                assertFailsWith<IllegalArgumentException> {
                    db.transaction(Propagation.NESTED) { throw IllegalArgumentException() }
                }
                db.transaction(Propagation.REQUIRES_NEW) { query("SELECT 3") }
                query("SELECT 4")
            }
        } finally {
            db.close()
        }
        val tx = events.filterIsInstance<TransactionFinished>()
        assertEquals(listOf(TransactionStatus.SAVEPOINT_RELEASED, TransactionStatus.SAVEPOINT_ROLLED_BACK,
            TransactionStatus.COMMITTED, TransactionStatus.COMMITTED), tx.map { it.status })
        assertTrue(tx.all { it.log })
        val outer = tx.last().transactionId
        val inner = tx[2].transactionId
        assertNotEquals(outer, inner)
        assertEquals(outer, tx[2].parentId)
        assertTrue(tx.take(2).all { it.transactionId == outer && it.depth == 1 })
        val sql = events.filterIsInstance<SqlFinished>()
        assertEquals(listOf(outer, outer, inner, outer), sql.map { it.call.transactionId })
        assertEquals(listOf(0, 1, 0, 0), sql.map { it.call.depth })
        assertTrue(sql.none { it.slow || it.log })
    }

    @Test
    fun preservesDriverErrorsAndCancellationWhenSinkFails() = runTest {
        val telemetry = SqlTelemetry(EventSink {
            events.add(it)
            error("broken sink")
        })
        for (stage in listOf("begin", "commit", "rollback", "query", "cancel", "timeout")) {
            val db = ConnectionPool(1, StandardTestDispatcher(testScheduler), telemetry = telemetry) { driver(stage) }
            try {
                val failure: Throwable = try {
                    db.transaction(timeoutMillis = 10) {
                        if (stage == "timeout") delay(20)
                        if (stage == "rollback") error("business")
                        query("private_sql", "private_value")
                    }
                    error("Expected transaction failure")
                } catch (error: Throwable) {
                    error
                }
                when (stage) {
                    "commit" -> assertTrue(failure is CommitResultUnknown)
                    "timeout" -> assertTrue(failure is TransactionTimeout)
                    "cancel" -> assertTrue(failure is CancellationException)
                    "query" -> assertEquals("private driver error", failure.message)
                    "rollback" -> assertEquals("business", failure.message)
                    else -> assertTrue(failure is IllegalStateException)
                }
            } finally {
                db.close()
            }
        }
        val tx = events.filterIsInstance<TransactionFinished>()
        assertEquals(listOf(TransactionStatus.BEGIN_FAILED, TransactionStatus.COMMIT_UNKNOWN, TransactionStatus.ROLLBACK_FAILED,
            TransactionStatus.ROLLED_BACK, TransactionStatus.ROLLED_BACK, TransactionStatus.ROLLED_BACK), tx.map { it.status })
        assertTrue(tx.all { it.log })
        assertEquals(DatabaseOutcome.TIMEOUT, tx.last().outcome)
        val sql = events.filterIsInstance<SqlFinished>()
        assertEquals(listOf(DatabaseOutcome.SUCCESS, DatabaseOutcome.FAILURE, DatabaseOutcome.CANCELLED), sql.map { it.outcome })
        assertTrue(sql.all { it.call.operation == SqlOperation.OTHER })
        assertFalse("private" in events.toString())
    }

    @Test
    fun balancesPoolGaugesAcrossTimeoutCancellationOpenFailureAndClose() = runTest {
        val monitor = Monitoring(this) {}
        fun pool() = checkNotNull(monitor.snapshot().database).pool
        val db = ConnectionPool(1, StandardTestDispatcher(testScheduler), acquireTimeoutMillis = 10,
            clock = testScheduler.timeSource, telemetry = SqlTelemetry(monitor)) { driver() }
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val owner = launch {
            db.transaction {
                entered.complete(Unit)
                finish.await()
            }
        }
        try {
            entered.await()
            val waiter = launch { db.transaction { error("unexpected acquisition") } }
            delay(1)
            assertEquals(1, pool().active)
            assertEquals(1, pool().waiting)
            waiter.cancelAndJoin()
            assertNull(withTimeoutOrNull(2) { db.transaction { true } })
            assertFailsWith<ConnectionAcquireTimeout> { db.transaction {} }
            assertEquals(0, pool().waiting)
            assertEquals(2L, pool().cancelled)
            assertEquals(1L, pool().timeouts)
            assertEquals(13_000L, pool().waitMicros)
            finish.complete(Unit)
            owner.join()
            assertEquals(1, pool().idle)
        } finally {
            finish.complete(Unit)
            db.close()
            db.close()
        }
        val broken = ConnectionPool(1, StandardTestDispatcher(testScheduler), telemetry = SqlTelemetry(monitor)) { error("connect") }
        try {
            assertFailsWith<IllegalStateException> { broken.transaction {} }
        } finally {
            broken.close()
        }
        assertEquals(1L, pool().openFailures)
        assertEquals(1L, pool().retired)
        assertEquals(0, pool().active)
        assertEquals(0, pool().idle)
        assertEquals(0, pool().capacity)
    }
}
