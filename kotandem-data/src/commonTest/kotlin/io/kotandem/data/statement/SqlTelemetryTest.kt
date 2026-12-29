package io.kotandem.data.statement

import io.kotandem.core.logging.DatabaseOutcome
import io.kotandem.core.logging.PoolChange
import io.kotandem.core.logging.RuntimeEvent
import io.kotandem.core.logging.SqlCall
import io.kotandem.core.logging.SqlFinished
import io.kotandem.core.logging.SqlOperation
import io.kotandem.core.logging.TransactionFinished
import io.kotandem.core.logging.TransactionStatus
import io.kotandem.data.pool.ConnectionPool
import io.kotandem.data.error.TransactionTimeout
import io.kotandem.data.transaction.Isolation
import io.kotandem.data.transaction.Propagation
import io.kotandem.data.transaction.SavepointConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: SqlTelemetryTest
 * Description: 验证 SQL 分类、慢查询与失败日志策略、拦截器隔离和事务关联。
 */
class SqlTelemetryTest {
    private val events = mutableListOf<RuntimeEvent>()

    private fun telemetry(
        slowQueryMillis: Long = 200,
        logStatements: Boolean = false,
        traceTransactions: Boolean = false,
        interceptors: List<SqlInterceptor> = emptyList(),
    ) = SqlTelemetry({ events.add(it) }, slowQueryMillis, logStatements, traceTransactions, interceptors)

    @Test
    fun concurrentTransactionsReceiveDistinctIds() = runTest {
        val monitor = telemetry()
        val ids = List(4) {
            async(Dispatchers.Default) {
                List(250) { TransactionTrace(monitor, kotlin.time.TimeSource.Monotonic, null).id }
            }
        }.awaitAll().flatten()
        assertEquals(1_000, ids.toSet().size)
    }

    @Test
    fun classificationUsesOnlyTheFirstKeywordAndNeverKeepsSql() {
        val telemetry = telemetry()
        val trace = TransactionTrace(telemetry, kotlin.time.TimeSource.Monotonic, null)
        assertEquals(SqlOperation.SELECT, telemetry.describe("  select * from users", 2, trace, 1).operation)
        assertEquals(SqlOperation.INSERT, telemetry.describe("INSERT INTO users VALUES ($1)", 1, null, 0).operation)
        assertEquals(SqlOperation.UPDATE, telemetry.describe("update users set name = $1", 1, null, 0).operation)
        assertEquals(SqlOperation.DELETE, telemetry.describe("delete from users", 0, null, 0).operation)
        assertEquals(SqlOperation.WITH, telemetry.describe("with chosen as (select 1) select * from chosen", 0, null, 0).operation)
        assertEquals(SqlOperation.OTHER, telemetry.describe("-- comment\nselect 1", 0, null, 0).operation)
        assertEquals(SqlOperation.OTHER, telemetry.describe("   ", 0, null, 0).operation)
        for (keyword in listOf("SELECT", "INSERT", "UPDATE")) {
            assertEquals(SqlOperation.valueOf(keyword), telemetry.describe("$keyword x", 0, null, 0).operation)
            assertEquals(SqlOperation.OTHER, telemetry.describe("${keyword}X x", 0, null, 0).operation)
        }
        val call = telemetry.describe("SELECT secret FROM users WHERE value = $1", 3, trace, 1)
        assertEquals(3, call.parameterCount)
        assertEquals(trace.id, call.transactionId)
        assertEquals(1, call.depth)
        assertFalse("secret" in call.toString())
    }

    @Test
    fun loggingIncludesSlowAndFailedCallsUnlessDisabledOrWidened() {
        val call = SqlCall(SqlOperation.SELECT, 1, 7, 0)
        val slow = telemetry(slowQueryMillis = 2)
        slow.after(call, 1_999, DatabaseOutcome.SUCCESS)
        slow.after(call, 2_000, DatabaseOutcome.SUCCESS)
        slow.after(call, 10, DatabaseOutcome.FAILURE)
        slow.after(call, 10, DatabaseOutcome.CANCELLED)
        slow.after(call, 10, DatabaseOutcome.TIMEOUT)
        val recorded = events.filterIsInstance<SqlFinished>()
        assertEquals(listOf(false, true, true, true, true), recorded.map { it.log })
        assertEquals(listOf(false, true, false, false, false), recorded.map { it.slow })
        assertEquals(listOf(
            DatabaseOutcome.SUCCESS, DatabaseOutcome.SUCCESS, DatabaseOutcome.FAILURE,
            DatabaseOutcome.CANCELLED, DatabaseOutcome.TIMEOUT,
        ), recorded.map { it.outcome })

        events.clear()
        val disabled = telemetry(slowQueryMillis = 0, logStatements = true)
        disabled.after(call, 10_000, DatabaseOutcome.SUCCESS)
        val all = assertNotNull(events.filterIsInstance<SqlFinished>().singleOrNull())
        assertTrue(all.log)
        assertFalse(all.slow)
    }

    @Test
    fun outcomeKeepsTimeoutAndCancellationDistinct() {
        assertEquals(DatabaseOutcome.TIMEOUT, TransactionTimeout().databaseOutcome())
        assertEquals(DatabaseOutcome.CANCELLED, CancellationException().databaseOutcome())
        assertEquals(DatabaseOutcome.FAILURE, IllegalStateException().databaseOutcome())
    }

    @Test
    fun interceptorAndSinkFailuresDoNotEscapeOrSkipOtherCallbacks() {
        val order = mutableListOf<String>()
        val first = object : SqlInterceptor {
            override fun before(call: SqlCall) {
                order.add("first.before")
                error("private interceptor failure")
            }

            override fun after(event: SqlFinished) {
                order.add("first.after")
                error("private after failure")
            }
        }
        val second = object : SqlInterceptor {
            override fun before(call: SqlCall) { order.add("second.before") }
            override fun after(event: SqlFinished) { order.add("second.after") }
        }
        val telemetry = telemetry(interceptors = listOf(first, second))
        val call = telemetry.describe("select 1", 0, null, 0)
        telemetry.before(call)
        telemetry.after(call, 1, DatabaseOutcome.SUCCESS)
        assertEquals(listOf("first.before", "second.before", "second.after", "first.after"), order)
        assertEquals(2, events.count { it == PoolChange.INTERCEPTOR_FAILED })

        val broken = SqlTelemetry({ error("private sink failure") })
        assertEquals(42, broken.measure(kotlin.time.TimeSource.Monotonic, "select 1", 0, null, 0) { 42 })
    }

    @Test
    fun poolTraceCorrelatesNestedSavepointsAndKeepsBindingsOutOfEvents() = runTest {
        val telemetry = telemetry(traceTransactions = true)
        val db = ConnectionPool(2, StandardTestDispatcher(testScheduler), telemetry = telemetry) {
            object : SavepointConnection {
                override fun begin() = Unit
                override fun begin(isolation: Isolation) = Unit
                override fun savepoint(depth: Int) = Unit
                override fun rollbackTo(depth: Int) = Unit
                override fun release(depth: Int) = Unit
                override fun query(sql: String, parameters: List<String?>) = listOf(parameters)
                override fun commit() = Unit
                override fun rollback() = Unit
                override fun close() = Unit
            }
        }
        try {
            db.transaction {
                query("SELECT 1")
                assertFailsWith<IllegalArgumentException> {
                    db.transaction(Propagation.NESTED) {
                        query("UPDATE users SET username = $1", "private-value")
                        throw IllegalArgumentException()
                    }
                }
                query("INSERT INTO audit VALUES ($1)", "private-value")
            }
        } finally {
            db.close()
        }
        val statements = events.filterIsInstance<SqlFinished>()
        assertEquals(listOf(SqlOperation.SELECT, SqlOperation.UPDATE, SqlOperation.INSERT), statements.map { it.call.operation })
        assertEquals(listOf(0, 1, 0), statements.map { it.call.depth })
        assertTrue(statements.map { it.call.transactionId }.distinct().size == 1)
        assertNotNull(statements.first().call.transactionId)
        assertTrue(events.none { "private-value" in it.toString() })

        val transactions = events.filterIsInstance<TransactionFinished>()
        assertEquals(listOf(1, 0), transactions.map { it.depth })
        assertEquals(
            listOf(TransactionStatus.SAVEPOINT_ROLLED_BACK, TransactionStatus.COMMITTED),
            transactions.map { it.status },
        )
        assertEquals(transactions[0].transactionId, transactions[1].transactionId)
        assertTrue(transactions.all { it.log })
        assertEquals(1, events.count { it == PoolChange.OPENED })
        assertEquals(0, events.count { it == PoolChange.OPEN_FAILED })
    }
}
