package io.kotandem.monitoring.lifecycle

import io.kotandem.core.lifecycle.withPlugins
import io.kotandem.core.logging.DatabaseOutcome
import io.kotandem.core.logging.PoolCapacity
import io.kotandem.core.logging.PoolChange
import io.kotandem.core.logging.PoolWait
import io.kotandem.core.logging.SqlCall
import io.kotandem.core.logging.SqlFinished
import io.kotandem.core.logging.SqlOperation
import io.kotandem.core.logging.TransactionFinished
import io.kotandem.core.logging.TransactionStatus
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * Project Name: KoTandem
 * Class Name: DatabaseMetricsTest
 * Description: 验证高频事件不入队、数据库日志字段白名单和队列饱和时的累计值。
 */
class DatabaseMetricsTest {
    @Test
    fun emitsOnlyPoolTimeoutAndOpenFailureDetails() = runBlocking {
        val lines = mutableListOf<String>()
        coroutineScope {
            val sink = Monitoring(this) { lines.add(it) }
            sink.record(PoolChange.WAITING)
            sink.record(PoolWait(5, DatabaseOutcome.CANCELLED))
            sink.record(PoolChange.WAITING)
            sink.record(PoolWait(10, DatabaseOutcome.TIMEOUT))
            sink.record(PoolChange.OPEN_FAILED)
            withPlugins(listOf(sink)) {}
        }
        val events = lines.map { Json.parseToJsonElement(it).jsonObject }
        assertEquals(listOf("pool.timeout", "pool.open_failed"), events.map { it.getValue("event").jsonPrimitive.content })
        assertEquals(listOf("WARN", "ERROR"), events.map { it.getValue("level").jsonPrimitive.content })
        assertEquals("10", events.first().getValue("duration_us").jsonPrimitive.content)
        val pool = events.last().getValue("database").jsonObject
        assertEquals("0", pool.getValue("pool_waiting").jsonPrimitive.content)
        assertEquals("1", pool.getValue("pool_cancelled_total").jsonPrimitive.content)
        assertEquals("1", pool.getValue("pool_timeouts_total").jsonPrimitive.content)
        assertEquals("1", pool.getValue("pool_open_failures_total").jsonPrimitive.content)
    }

    @Test
    fun filtersCountersAndPreservesMetricsWhenFull() = runBlocking {
        val lines = mutableListOf<String>()
        val call = SqlCall(SqlOperation.SELECT, 1, 7, 0)
        val monitor = coroutineScope {
            val sink = Monitoring(this, capacity = 3) { lines.add(it) }
            val wait = PoolWait(20, DatabaseOutcome.SUCCESS)
            assertFalse(wait.shouldLog())
            sink.record(PoolCapacity(4))
            sink.record(PoolChange.WAITING)
            sink.record(wait)
            sink.record(SqlFinished(call, 100, DatabaseOutcome.SUCCESS, slow = false, log = false))
            sink.record(SqlFinished(call, 2000, DatabaseOutcome.SUCCESS, slow = true, log = true))
            sink.record(SqlFinished(call, 300, DatabaseOutcome.FAILURE, slow = false, log = true))
            sink.record(TransactionFinished(7, 2, 0, TransactionStatus.ROLLED_BACK, DatabaseOutcome.FAILURE, 3000, true))
            sink.record(SqlFinished(call, 4000, DatabaseOutcome.CANCELLED, slow = true, log = true))
            withPlugins(listOf(sink)) { sink }
        }
        val metrics = monitor.snapshot()
        assertEquals(1L, metrics.dropped)
        assertEquals(0L, metrics.writeFailures)
        val db = checkNotNull(metrics.database)
        assertEquals(4L, db.statements)
        assertEquals(2L, db.slow)
        assertEquals(6400L, db.durationMicros)
        assertEquals(4000L, db.maxMicros)
        assertEquals(1L, db.failed)
        assertEquals(1L, db.cancelled)
        assertEquals(1L, db.rollbacks)
        val events = lines.map { Json.parseToJsonElement(it).jsonObject }
        assertEquals(listOf("sql.slow", "sql.completed", "transaction.completed"), events.map { it.getValue("event").jsonPrimitive.content })
        assertEquals(listOf("WARN", "ERROR", "WARN"), events.map { it.getValue("level").jsonPrimitive.content })
        assertEquals("2", events.last().getValue("parent_transaction_id").jsonPrimitive.content)
        val totals = events.first().getValue("database").jsonObject
        assertEquals("6400", totals.getValue("sql_duration_us_total").jsonPrimitive.content)
        assertEquals("4", totals.getValue("sql_total").jsonPrimitive.content)
        assertEquals("1", totals.getValue("rollbacks_total").jsonPrimitive.content)
        assertEquals(26, totals.size)
        assertEquals(totals, events.last()["database"])
        val common = setOf("timestamp", "event", "level", "database", "transaction_id", "depth", "duration_us", "outcome",
            "rpc_total", "rpc_5xx_total", "subscriptions_closed_total", "acknowledged_total", "notifications_total",
            "disconnects_total", "cache_hits_total", "cache_misses_total", "cache_failures_total", "dropped_total", "write_failures_total")
        assertEquals(common + setOf("operation", "parameter_count"), events.first().keys)
        assertEquals(common + setOf("transaction_status", "parent_transaction_id"), events.last().keys)
    }
}
