package io.kotandem.data.pool

import io.kotandem.core.logging.DatabaseOutcome
import io.kotandem.core.logging.EventSink
import io.kotandem.core.logging.PoolChange
import io.kotandem.core.logging.PoolWait
import io.kotandem.core.logging.TransactionFinished
import io.kotandem.data.repository.Column
import io.kotandem.data.repository.SqlTable
import io.kotandem.data.error.ConnectionAcquireTimeout
import io.kotandem.data.statement.SqlParameter
import io.kotandem.data.statement.SqlResult
import io.kotandem.data.statement.SqlTelemetry
import io.kotandem.data.transaction.SqlConnection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource

/**
 * Project Name: KoTandem
 * Class Name: ConnectionPoolTest
 * Description: 验证连接池的事务归属、排队超时、取消、故障恢复和定时回收。
 */
class ConnectionPoolTest {
    private val events = mutableListOf<String>()

    private fun open(failCleanup: Boolean = false, reusable: () -> Boolean = { true }): SqlConnection {
        events.add("open")
        return object : SqlConnection {
            override fun prepareForReuse(): Boolean = reusable()

            override fun begin() {
                events.add("begin")
            }

            override fun query(sql: String, parameters: List<String?>): List<List<String?>> {
                events.add("query")
                return listOf(parameters)
            }

            override fun commit() {
                events.add("commit")
            }

            override fun rollback() {
                events.add("rollback")
                if (failCleanup) error("rollback")
            }

            override fun close() {
                events.add("close")
                if (failCleanup) error("close")
            }
        }
    }

    @Test
    fun recycledSlotDoesNotWaitForCallerToResume() = runTest {
        val replies = ArrayDeque<Runnable>()
        val pausedCaller = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                replies.addLast(block)
            }
        }
        val pool = ConnectionPool(1, StandardTestDispatcher(testScheduler)) { open() }
        val first = launch(pausedCaller, start = CoroutineStart.UNDISPATCHED) {
            pool.transaction { query("first") }
        }
        try {
            testScheduler.runCurrent()
            assertEquals(1, replies.size)
            assertTrue(first.isActive)
            pool.transaction { query("second") }
            assertEquals(1, events.count { it == "open" })
            assertEquals(2, events.count { it == "commit" })
        } finally {
            while (replies.isNotEmpty()) replies.removeFirst().run()
            first.join()
            pool.close()
        }
    }

    @Test
    fun reloadPinsNestedTransactionsAndClosesRejectedCandidate() = runTest {
        fun pool() = ConnectionPool(1, StandardTestDispatcher(testScheduler)) { open() }
        val initial = pool()
        val database = ReloadableDatabase(initial) { error("Unexpected cleanup failure") }
        assertFailsWith<IllegalArgumentException> { database.replace(initial) {} }
        database.transaction {
            val outer = this
            database.replace(pool()) { it.transaction { query("probe") } }
            database.transaction { assertSame(outer, this) }
            assertEquals(0, events.count { it == "close" })
        }
        assertEquals(1, events.count { it == "close" })
        assertFailsWith<IllegalStateException> {
            database.replace(pool()) { it.transaction { query("probe") }; error("schema") }
        }
        assertEquals(2, events.count { it == "close" })
        database.transaction { query("still active") }
        database.close()
        assertEquals(3, events.count { it == "close" })
    }

    @Test
    fun transactionSessionsExpireAndIdleConnectionClosesOnce() = runTest {
        val pool = ConnectionPool(1, StandardTestDispatcher(testScheduler)) { open() }
        val escaped = pool.transaction { this }
        assertFailsWith<IllegalStateException> { escaped.query("SELECT 1") }
        assertEquals("A", pool.transaction { query("SELECT $1", "A").single().single() })
        pool.close()
        pool.close()
        assertFailsWith<IllegalStateException> { pool.transaction { Unit } }
        assertEquals(listOf("open", "begin", "commit", "begin", "query", "commit", "close"), events)
    }

    @Test
    fun unsupportedDriverUsesTransactionAndCaughtMappingFailurePreventsCommit() = runTest {
        val pool = ConnectionPool(1, StandardTestDispatcher(testScheduler)) {
            object : SqlConnection by open() {
                override fun fetch(sql: String, parameters: List<String?>): SqlResult {
                    events.add("fetch")
                    return SqlResult(listOf("id"), listOf(parameters))
                }
            }
        }
        val id = Column<String>("id", SqlParameter::text)
        val table = SqlTable("items", id, listOf(id), emptySet()) { long("id") }
        try {
            assertEquals(7L, table.findById(pool, "7"))
            val failure = assertFailsWith<IllegalStateException> {
                pool.transaction {
                    assertFailsWith<IllegalStateException> { table.findById(pool, "invalid") }
                }
            }
            assertEquals("Transaction marked for rollback", failure.message)
        } finally {
            pool.close()
        }
        assertEquals(listOf("open", "begin", "fetch", "commit", "begin", "fetch", "rollback", "close"), events)
    }

    @Test
    fun cancelledCallerDoesNotAcquireAnAvailableSlot() = runTest {
        val waits = mutableListOf<DatabaseOutcome>()
        var releases = 0
        val telemetry = SqlTelemetry(EventSink {
            if (it is PoolWait) waits.add(it.outcome)
            if (it == PoolChange.RELEASED) releases++
        })
        val pool = ConnectionPool(1, StandardTestDispatcher(testScheduler), telemetry = telemetry) { open() }
        try {
            launch {
                cancel()
                pool.transaction { error("Cancelled caller reached transaction") }
            }.join()
            assertEquals(emptyList(), events)
            pool.transaction { Unit }
            assertEquals(listOf(DatabaseOutcome.CANCELLED, DatabaseOutcome.SUCCESS), waits)
            assertEquals(1, releases)
        } finally {
            pool.close()
        }
    }

    @Test
    fun timeoutAndCancelledOwnerReturnCapacity() = runTest {
        val pool = ConnectionPool(1, StandardTestDispatcher(testScheduler), 100) { open() }
        val ready = CompletableDeferred<Unit>()
        val first = launch {
            pool.transaction {
                ready.complete(Unit)
                awaitCancellation()
            }
        }
        ready.await()
        val timeout = assertFailsWith<ConnectionAcquireTimeout> { pool.transaction { Unit } }
        assertEquals("Database connection wait timed out", timeout.message)
        first.cancelAndJoin()
        pool.transaction { Unit }
        pool.close()
        assertEquals(listOf("open", "begin", "rollback", "begin", "commit", "close"), events)
    }

    @Test
    fun cancellationAfterCommitStillReturnsTheConnection() = runTest {
        var owner: Job? = null
        val telemetry = SqlTelemetry(EventSink { if (it is TransactionFinished) owner?.cancel() })
        val pool = ConnectionPool(1, StandardTestDispatcher(testScheduler), telemetry = telemetry) { open() }
        try {
            val first = launch {
                owner = coroutineContext[Job]
                pool.transaction { Unit }
            }
            first.join()
            assertTrue(first.isCancelled)
            owner = null
            pool.transaction { Unit }
        } finally {
            pool.close()
        }
        assertEquals(listOf("open", "begin", "commit", "begin", "commit", "close"), events)
    }

    @Test
    fun failurePreservesCauseAndReleasesSlot() = runTest {
        var attempts = 0
        val pool = ConnectionPool(1, StandardTestDispatcher(testScheduler)) {
            if (++attempts == 1) error("connect")
            open(failCleanup = attempts == 2)
        }
        assertFailsWith<IllegalStateException> { pool.transaction { Unit } }
        val cause = IllegalArgumentException("business")
        val failure = assertFailsWith<IllegalArgumentException> { pool.transaction { throw cause } }
        // JVM 协程恢复异常栈时可能复制异常并将原始对象保留在 cause 中。
        assertSame(cause, failure.cause ?: failure)
        assertEquals(listOf("rollback", "close"), cause.suppressedExceptions.map { it.message })
        pool.transaction { Unit }
        pool.close()
        assertEquals(3, attempts)
    }

    @Test
    fun nestedCallsJoinOnlyTheOwningPoolAndJob() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val pool = ConnectionPool(1, dispatcher) { open() }
        val other = ConnectionPool(1, dispatcher) { open() }
        pool.transaction {
            val outer = this
            pool.transaction { assertSame(outer, this) }
            pool.withSession { assertSame(outer, this) }
            other.transaction { query("SELECT 1") }
            coroutineScope {
                launch {
                    assertFailsWith<IllegalStateException> { pool.transaction { query("SELECT 2") } }
                    assertFailsWith<IllegalStateException> { outer.query("SELECT 3") }
                }
            }
            query("SELECT 4")
        }
        pool.close()
        other.close()
        assertEquals(listOf("open", "begin", "open", "begin", "query", "commit", "query", "commit", "close", "close"), events)
    }

    @Test
    fun caughtInnerFailurePreventsCommit() = runTest {
        val pool = ConnectionPool(1, StandardTestDispatcher(testScheduler)) { open() }
        val failure = assertFailsWith<IllegalStateException> {
            pool.transaction {
                query("INSERT")
                assertFailsWith<IllegalArgumentException> { pool.transaction { throw IllegalArgumentException("abort") } }
                assertFailsWith<IllegalStateException> { query("UPDATE") }
            }
        }
        assertEquals("Transaction marked for rollback", failure.message)
        pool.close()
        assertEquals(listOf("open", "begin", "query", "rollback", "close"), events)
    }

    @Test
    fun idleTimeoutRestartsOnReturnAndClosesWithoutAnotherBorrow() = runTest {
        val pool = ConnectionPool(
            1, StandardTestDispatcher(testScheduler), idleTimeoutMillis = 100, maxLifetimeMillis = 0,
            clock = testScheduler.timeSource,
        ) { open() }
        pool.transaction { Unit }
        delay(80)
        pool.transaction { delay(50) }
        delay(99)
        assertEquals(listOf("open", "begin", "commit", "begin", "commit"), events)
        delay(2)
        assertEquals("close", events.last())
        pool.close()
        assertEquals(1, events.count { it == "close" })
    }

    @Test
    fun lifetimeSurvivesReuseAndNeverInterruptsActiveTransactions() = runTest {
        val pool = ConnectionPool(
            1, StandardTestDispatcher(testScheduler), idleTimeoutMillis = 0, maxLifetimeMillis = 100,
            clock = testScheduler.timeSource,
        ) { open() }
        pool.transaction { Unit }
        delay(80)
        pool.transaction {
            delay(40)
            query("SELECT 1")
        }
        assertEquals(listOf("open", "begin", "commit", "begin", "query", "commit", "close"), events)
        pool.transaction { Unit }
        delay(101)
        assertEquals(2, events.count { it == "close" })
        pool.close()
    }

    @Test
    fun earlierLifetimeWakesMaintenanceEvenWhenReturnedLast() = runTest {
        val pool = ConnectionPool(
            2, StandardTestDispatcher(testScheduler), idleTimeoutMillis = 0, maxLifetimeMillis = 100,
            clock = testScheduler.timeSource,
        ) { open() }
        val first = launch { pool.transaction { delay(60) } }
        delay(30)
        pool.transaction { Unit }
        first.join()
        delay(41)
        assertEquals(1, events.count { it == "close" })
        delay(30)
        assertEquals(2, events.count { it == "close" })
        pool.close()
    }

    @Test
    fun borrowRejectsExpiredAndBrokenConnectionsBeforeRunningBusinessCode() = runTest {
        val clock = TestTimeSource()
        var checks = 0
        val pool = ConnectionPool(
            1, StandardTestDispatcher(testScheduler), idleTimeoutMillis = 100, maxLifetimeMillis = 200, clock = clock,
        ) {
            open {
                checks++
                false
            }
        }
        pool.transaction { Unit }
        clock += 100.milliseconds
        pool.transaction { Unit }
        assertEquals(0, checks)
        pool.transaction { query("INSERT") }
        pool.close()
        assertEquals(1, checks)
        assertEquals(3, events.count { it == "open" })
        assertEquals(3, events.count { it == "close" })
        assertEquals(1, events.count { it == "query" })
    }

    @Test
    fun failedReuseCheckReleasesCapacityAndPreservesCleanupError() = runTest {
        var attempts = 0
        val pool = ConnectionPool(1, StandardTestDispatcher(testScheduler)) {
            if (++attempts == 1) open(failCleanup = true) { error("check") } else open()
        }
        pool.transaction { Unit }
        val failure = assertFailsWith<IllegalStateException> { pool.transaction { query("unexpected") } }
        assertEquals("check", failure.message)
        assertEquals("close", (failure.cause ?: failure).suppressedExceptions.single().message)
        pool.transaction { Unit }
        pool.close()
        assertEquals(listOf("open", "begin", "commit", "close", "open", "begin", "commit", "close"), events)
    }

    @Test
    fun backgroundCloseFailureIsReportedAtShutdown() = runTest {
        val pool = ConnectionPool(
            1, StandardTestDispatcher(testScheduler), idleTimeoutMillis = 20, clock = testScheduler.timeSource,
        ) { open(failCleanup = true) }
        pool.transaction { Unit }
        delay(21)
        assertEquals("close", events.last())
        assertEquals("close", assertFailsWith<IllegalStateException> { pool.close() }.message)
        pool.close()
        assertEquals(1, events.count { it == "close" })
    }

    @Test
    fun shutdownDefersClosingBusyConnection() = runTest {
        val pool = ConnectionPool(1, StandardTestDispatcher(testScheduler)) { open() }
        val ready = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val active = launch {
            pool.transaction {
                ready.complete(Unit)
                finish.await()
            }
        }
        ready.await()
        pool.close()
        assertEquals(listOf("open", "begin"), events)
        finish.complete(Unit)
        active.join()
        assertEquals(listOf("open", "begin", "commit", "close"), events)
    }
}
