package io.kotandem.monitoring.lifecycle

import io.kotandem.core.logging.DatabaseEvent
import io.kotandem.core.logging.DatabaseOutcome
import io.kotandem.core.logging.PoolCapacity
import io.kotandem.core.logging.PoolChange
import io.kotandem.core.logging.PoolWait
import io.kotandem.core.logging.SqlFinished
import io.kotandem.core.logging.TransactionFinished
import io.kotandem.core.logging.TransactionStatus
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** 当前池容量、业务占用名额、空闲连接和等待者，以及本进程累计借用和物理连接变化。 */
data class PoolMetrics(
    val capacity: Int = 0,
    val active: Int = 0,
    val idle: Int = 0,
    val waiting: Int = 0,
    val acquired: Long = 0,
    val waitMicros: Long = 0,
    val timeouts: Long = 0,
    val cancelled: Long = 0,
    val opened: Long = 0,
    val retired: Long = 0,
    val openFailures: Long = 0,
)

/** 一个监控出口的数据库累计值。保存点单独统计，避免把局部成功当作事务提交。 */
data class DatabaseMetrics(
    val statements: Long = 0,
    val slow: Long = 0,
    val failed: Long = 0,
    val cancelled: Long = 0,
    val durationMicros: Long = 0,
    val maxMicros: Long = 0,
    val transactions: Long = 0,
    val transactionMicros: Long = 0,
    val commits: Long = 0,
    val rollbacks: Long = 0,
    val transactionErrors: Long = 0,
    val transactionTimeouts: Long = 0,
    val savepoints: Long = 0,
    val savepointRollbacks: Long = 0,
    val interceptorFailures: Long = 0,
    val pool: PoolMetrics = PoolMetrics(),
) {
    internal fun record(event: DatabaseEvent): DatabaseMetrics = when (event) {
        is SqlFinished -> copy(
            statements = statements + 1,
            slow = slow + if (event.slow) 1 else 0,
            failed = failed + if (event.outcome == DatabaseOutcome.FAILURE) 1 else 0,
            cancelled = cancelled + if (event.outcome == DatabaseOutcome.CANCELLED || event.outcome == DatabaseOutcome.TIMEOUT) 1 else 0,
            durationMicros = durationMicros + event.durationMicros,
            maxMicros = maxOf(maxMicros, event.durationMicros),
        )
        is TransactionFinished -> if (event.depth > 0) {
            copy(
                savepoints = savepoints + 1,
                savepointRollbacks = savepointRollbacks + if (event.status == TransactionStatus.SAVEPOINT_ROLLED_BACK) 1 else 0,
                transactionErrors = transactionErrors + if (event.status == TransactionStatus.SAVEPOINT_FAILED) 1 else 0,
            )
        } else {
            copy(
                transactions = transactions + 1,
                transactionMicros = transactionMicros + event.durationMicros,
                commits = commits + if (event.status == TransactionStatus.COMMITTED) 1 else 0,
                rollbacks = rollbacks + if (event.status == TransactionStatus.ROLLED_BACK) 1 else 0,
                transactionErrors = transactionErrors + if (event.status == TransactionStatus.COMMITTED ||
                    event.status == TransactionStatus.ROLLED_BACK) 0 else 1,
                transactionTimeouts = transactionTimeouts + if (event.outcome == DatabaseOutcome.TIMEOUT) 1 else 0,
            )
        }
        is PoolCapacity -> copy(pool = pool.copy(capacity = pool.capacity + event.delta))
        is PoolWait -> copy(pool = pool.copy(
            waiting = pool.waiting - 1,
            waitMicros = pool.waitMicros + event.durationMicros,
            active = pool.active + if (event.outcome == DatabaseOutcome.SUCCESS) 1 else 0,
            acquired = pool.acquired + if (event.outcome == DatabaseOutcome.SUCCESS) 1 else 0,
            timeouts = pool.timeouts + if (event.outcome == DatabaseOutcome.TIMEOUT) 1 else 0,
            cancelled = pool.cancelled + if (event.outcome == DatabaseOutcome.CANCELLED) 1 else 0,
        ))
        PoolChange.WAITING -> copy(pool = pool.copy(waiting = pool.waiting + 1))
        PoolChange.RELEASED -> copy(pool = pool.copy(active = pool.active - 1))
        PoolChange.IDLE_ADDED -> copy(pool = pool.copy(idle = pool.idle + 1))
        PoolChange.IDLE_REMOVED -> copy(pool = pool.copy(idle = pool.idle - 1))
        PoolChange.OPENED -> copy(pool = pool.copy(opened = pool.opened + 1))
        PoolChange.RETIRED -> copy(pool = pool.copy(retired = pool.retired + 1))
        PoolChange.OPEN_FAILED -> copy(pool = pool.copy(openFailures = pool.openFailures + 1))
        PoolChange.INTERCEPTOR_FAILED -> copy(interceptorFailures = interceptorFailures + 1)
    }

    internal fun json() = buildJsonObject {
        put("sql_total", statements)
        put("sql_slow_total", slow)
        put("sql_failed_total", failed)
        put("sql_cancelled_total", cancelled)
        put("sql_duration_us_total", durationMicros)
        put("sql_max_us", maxMicros)
        put("transactions_total", transactions)
        put("transaction_duration_us_total", transactionMicros)
        put("commits_total", commits)
        put("rollbacks_total", rollbacks)
        put("transaction_errors_total", transactionErrors)
        put("transaction_timeouts_total", transactionTimeouts)
        put("savepoints_total", savepoints)
        put("savepoint_rollbacks_total", savepointRollbacks)
        put("interceptor_failures_total", interceptorFailures)
        put("pool_capacity", pool.capacity)
        put("pool_active", pool.active)
        put("pool_idle", pool.idle)
        put("pool_waiting", pool.waiting)
        put("pool_acquired_total", pool.acquired)
        put("pool_wait_us_total", pool.waitMicros)
        put("pool_timeouts_total", pool.timeouts)
        put("pool_cancelled_total", pool.cancelled)
        put("pool_opened_total", pool.opened)
        put("pool_retired_total", pool.retired)
        put("pool_open_failures_total", pool.openFailures)
    }
}

internal fun DatabaseEvent.shouldLog(): Boolean = when (this) {
    is SqlFinished -> log
    is TransactionFinished -> log
    is PoolWait -> outcome == DatabaseOutcome.TIMEOUT
    is PoolCapacity -> false
    is PoolChange -> this == PoolChange.OPEN_FAILED
}

internal fun DatabaseEvent.level(): String = when (this) {
    is SqlFinished -> when {
        outcome == DatabaseOutcome.FAILURE -> "ERROR"
        slow || outcome != DatabaseOutcome.SUCCESS -> "WARN"
        else -> "INFO"
    }
    is TransactionFinished -> when (status) {
        TransactionStatus.COMMITTED, TransactionStatus.SAVEPOINT_RELEASED -> "INFO"
        TransactionStatus.ROLLED_BACK, TransactionStatus.SAVEPOINT_ROLLED_BACK -> "WARN"
        else -> "ERROR"
    }
    is PoolWait -> "WARN"
    else -> "ERROR"
}

internal fun JsonObjectBuilder.databaseEvent(event: DatabaseEvent) {
    when (event) {
        is SqlFinished -> {
            put("event", if (event.slow) "sql.slow" else "sql.completed")
            put("operation", event.call.operation.name)
            put("parameter_count", event.call.parameterCount)
            event.call.transactionId?.let { put("transaction_id", it) }
            put("depth", event.call.depth)
            put("duration_us", event.durationMicros)
            put("outcome", event.outcome.name)
        }
        is TransactionFinished -> {
            put("event", if (event.depth > 0) "transaction.savepoint" else "transaction.completed")
            put("transaction_id", event.transactionId)
            event.parentId?.let { put("parent_transaction_id", it) }
            put("depth", event.depth)
            put("transaction_status", event.status.name)
            put("outcome", event.outcome.name)
            put("duration_us", event.durationMicros)
        }
        is PoolWait -> {
            put("event", "pool.timeout")
            put("duration_us", event.durationMicros)
        }
        PoolChange.OPEN_FAILED -> put("event", "pool.open_failed")
        else -> error("Counters are not queued")
    }
}
