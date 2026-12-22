package io.kotandem.data.pool

import io.kotandem.core.context.Deadline
import io.kotandem.core.context.RequestContext
import io.kotandem.core.context.withRequestContext
import io.kotandem.data.error.TransactionTimeout
import io.kotandem.data.statement.SqlParameter
import io.kotandem.data.statement.SqlResult
import io.kotandem.data.transaction.AsyncSqlConnection
import io.kotandem.data.transaction.Isolation
import io.kotandem.data.transaction.PrimaryKeyRead
import io.kotandem.data.transaction.Propagation
import io.kotandem.data.transaction.SavepointConnection
import io.kotandem.data.transaction.SingleReadConnection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * Project Name: KoTandem
 * Class Name: AsyncConnectionTest
 * Description: 验证连接池优先等待 AsyncSqlConnection 的挂起版本，并在取消、期限和回收失败时保持事务语义。
 */
class AsyncConnectionTest {
    /**
     * Project Name: KoTandem
     * Class Name: Probe
     * Description: 记录同步与挂起调用替身，并让查询在取消测试中无限等待。
     */
    private class Probe : AsyncSqlConnection, SavepointConnection, SingleReadConnection {
        val async = mutableListOf<String>()
        val sync = mutableListOf<String>()
        var suspendsBegin = false
        var suspendsQuery = false
        var suspendsRead = false
        var reusable = true
        var closes = 0

        override suspend fun prepareForReuseAsync(): Boolean {
            currentCoroutineContext().ensureActive()
            async.add("reuse")
            return reusable
        }

        override fun prepareForReuse(): Boolean {
            sync.add("reuse")
            return true
        }

        override suspend fun beginAsync() {
            async.add("begin")
        }

        override suspend fun beginAsync(isolation: Isolation) {
            async.add("begin ${isolation.name}")
            if (suspendsBegin) awaitCancellation()
        }

        override fun begin() {
            sync.add("begin")
            error("Sync begin must not run for an async connection")
        }

        override fun begin(isolation: Isolation) {
            sync.add("begin ${isolation.name}")
            error("Sync begin must not run for an async connection")
        }

        override suspend fun savepointAsync(depth: Int) {
            async.add("savepoint $depth")
        }

        override fun savepoint(depth: Int) {
            sync.add("savepoint $depth")
            error("Sync savepoint must not run for an async connection")
        }

        override suspend fun rollbackToAsync(depth: Int) {
            async.add("rollbackTo $depth")
        }

        override fun rollbackTo(depth: Int) {
            sync.add("rollbackTo $depth")
            error("Sync rollbackTo must not run for an async connection")
        }

        override suspend fun releaseAsync(depth: Int) {
            async.add("release $depth")
        }

        override fun release(depth: Int) {
            sync.add("release $depth")
            error("Sync release must not run for an async connection")
        }

        override suspend fun queryAsync(sql: String, parameters: List<String?>): List<List<String?>> {
            async.add("query")
            if (suspendsQuery) awaitCancellation()
            return listOf(parameters)
        }

        override fun query(sql: String, parameters: List<String?>): List<List<String?>> {
            sync.add("query")
            error("Sync query must not run for an async connection")
        }

        override suspend fun fetchAsync(sql: String, parameters: List<String?>): SqlResult {
            async.add("fetch")
            return SqlResult(listOf("v"), listOf(listOf(parameters.firstOrNull())))
        }

        override fun fetch(sql: String, parameters: List<String?>): SqlResult {
            sync.add("fetch")
            error("Sync fetch must not run for an async connection")
        }

        override suspend fun commitAsync() {
            async.add("commit")
        }

        override fun commit() {
            sync.add("commit")
            error("Sync commit must not run for an async connection")
        }

        override suspend fun rollbackAsync() {
            currentCoroutineContext().ensureActive()
            async.add("rollback")
        }

        override fun rollback() {
            sync.add("rollback")
            error("Sync rollback must not run for an async connection")
        }

        override suspend fun readByIdAsync(read: PrimaryKeyRead<*>): SqlResult {
            async.add("read")
            if (suspendsRead) awaitCancellation()
            return SqlResult(listOf("v"), listOf(listOf(read.parameter().encoded)))
        }

        override fun readById(read: PrimaryKeyRead<*>): SqlResult {
            sync.add("read")
            error("Sync readById must not run for an async connection")
        }

        override fun close() {
            closes++
        }
    }

    @Test
    fun poolUsesSuspendVariantsForTransactionsAndNestedSavepoints() = runTest {
        val probe = Probe()
        val pool = ConnectionPool(1, StandardTestDispatcher(testScheduler)) { probe }
        try {
            pool.transaction(isolation = Isolation.SERIALIZABLE) {
                assertEquals(listOf(listOf("a")), query("SELECT $1", "a"))
                assertEquals("b", fetch("SELECT $1", SqlParameter.text("b")).one { text("v") })
                pool.transaction(Propagation.NESTED) { query("SELECT 2") }
                assertFailsWith<IllegalArgumentException> {
                    pool.transaction(Propagation.NESTED) { throw IllegalArgumentException("inner") }
                }
            }
        } finally {
            pool.close()
        }
        assertEquals(
            listOf(
                "begin SERIALIZABLE", "query", "fetch", "savepoint 1", "query", "release 1",
                "savepoint 1", "rollbackTo 1", "release 1", "commit",
            ),
            probe.async,
        )
        assertTrue(probe.sync.isEmpty())
        assertEquals(1, probe.closes)
    }

    @Test
    fun cancellationRollsBackAndReusesTheSuspendedConnection() = runTest {
        val probe = Probe()
        probe.suspendsQuery = true
        var opened = 0
        val pool = ConnectionPool(1, StandardTestDispatcher(testScheduler)) {
            opened++
            probe
        }
        try {
            val entered = CompletableDeferred<Unit>()
            val worker = launch {
                pool.transaction {
                    entered.complete(Unit)
                    query("SELECT slow")
                }
            }
            entered.await()
            worker.cancelAndJoin()
            probe.suspendsQuery = false
            pool.transaction { query("SELECT 1") }
        } finally {
            pool.close()
        }
        assertEquals(1, opened)
        assertEquals(
            listOf(
                "begin DEFAULT", "query", "rollback", "reuse", "reuse", "begin DEFAULT", "query", "commit",
            ),
            probe.async,
        )
        assertTrue(probe.sync.isEmpty())
        assertEquals(1, probe.closes)
    }

    @Test
    fun requestDeadlineCancelsSuspendedQueryAndRecyclesAfterRollback() = runTest {
        val probe = Probe()
        probe.suspendsQuery = true
        val pool = ConnectionPool(1, StandardTestDispatcher(testScheduler), clock = testScheduler.timeSource) { probe }
        try {
            val context = RequestContext(
                "request-1", "trace-1", procedure = "v1.test.query",
                deadline = Deadline.after(25.milliseconds, testScheduler.timeSource),
            )
            assertFailsWith<TransactionTimeout> {
                withRequestContext(context) {
                    pool.transaction { query("SELECT slow") }
                }
            }
        } finally {
            pool.close()
        }
        assertEquals(listOf("begin DEFAULT", "query", "rollback", "reuse"), probe.async)
        assertTrue(probe.sync.isEmpty())
    }

    @Test
    fun transactionTimeoutCancelsSuspendedQueryAndReusesConnection() = runTest {
        val probe = Probe()
        probe.suspendsQuery = true
        val pool = ConnectionPool(1, StandardTestDispatcher(testScheduler), clock = testScheduler.timeSource) { probe }
        try {
            assertFailsWith<TransactionTimeout> {
                pool.transaction(timeoutMillis = 25) { query("SELECT slow") }
            }
        } finally {
            pool.close()
        }
        assertEquals(listOf("begin DEFAULT", "query", "rollback", "reuse"), probe.async)
        assertTrue(probe.sync.isEmpty())
    }

    @Test
    fun requestDeadlineCancelsSuspendedBeginAndRetiresTheConnection() = runTest {
        val probe = Probe()
        probe.suspendsBegin = true
        val pool = ConnectionPool(1, StandardTestDispatcher(testScheduler), clock = testScheduler.timeSource) { probe }
        try {
            val context = RequestContext(
                "request-begin", "trace-begin", procedure = "v1.test.begin",
                deadline = Deadline.after(25.milliseconds, testScheduler.timeSource),
            )
            assertFailsWith<TransactionTimeout> {
                withRequestContext(context) {
                    pool.transaction { query("SELECT never") }
                }
            }
        } finally {
            pool.close()
        }
        assertEquals(listOf("begin DEFAULT"), probe.async)
        assertEquals(1, probe.closes)
        assertTrue(probe.sync.isEmpty())
    }

    @Test
    fun independentAsyncReadUsesSuspendVariantAndReuseCheck() = runTest {
        val probe = Probe()
        val pool = ConnectionPool(1, StandardTestDispatcher(testScheduler)) { probe }
        val read: PrimaryKeyRead<String> = PrimaryKeyRead(
            "SELECT $1", { SqlParameter.text("7") },
        ) { result -> result.one { text("v") } }
        try {
            assertEquals("7", pool.readById(read))
            assertEquals("7", pool.readById(read))
        } finally {
            pool.close()
        }
        assertEquals(listOf("read", "reuse", "read"), probe.async)
        assertTrue(probe.sync.isEmpty())
    }

    @Test
    fun independentAsyncReadHonorsRequestDeadlineAndReusesAfterCancellation() = runTest {
        val probe = Probe()
        probe.suspendsRead = true
        val pool = ConnectionPool(1, StandardTestDispatcher(testScheduler), clock = testScheduler.timeSource) { probe }
        val read: PrimaryKeyRead<String> = PrimaryKeyRead(
            "SELECT $1", { SqlParameter.text("7") },
        ) { result -> result.one { text("v") } }
        try {
            val context = RequestContext(
                "request-read", "trace-read", procedure = "v1.test.read",
                deadline = Deadline.after(25.milliseconds, testScheduler.timeSource),
            )
            assertFailsWith<TransactionTimeout> {
                withRequestContext(context) { pool.readById(read) }
            }
        } finally {
            pool.close()
        }
        assertEquals(listOf("read", "reuse"), probe.async)
        assertTrue(probe.sync.isEmpty())
    }

    @Test
    fun failedAsyncReuseReplacesConnectionWithoutSyncFallback() = runTest {
        val probes = mutableListOf<Probe>()
        val pool = ConnectionPool(1, StandardTestDispatcher(testScheduler), maxLifetimeMillis = 0) {
            Probe().also { probes.add(it) }.also { if (probes.size == 1) it.reusable = false }
        }
        try {
            pool.transaction { query("SELECT 1") }
            pool.transaction { query("SELECT 2") }
        } finally {
            pool.close()
        }
        assertEquals(2, probes.size)
        assertEquals(listOf("begin DEFAULT", "query", "commit", "reuse"), probes[0].async)
        assertEquals(listOf("begin DEFAULT", "query", "commit"), probes[1].async)
        assertTrue(probes.all { it.sync.isEmpty() })
        assertEquals(1, probes[0].closes)
    }
}
