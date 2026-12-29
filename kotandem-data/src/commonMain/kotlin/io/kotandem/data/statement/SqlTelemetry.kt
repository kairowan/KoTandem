package io.kotandem.data.statement

import io.kotandem.core.logging.DatabaseEvent
import io.kotandem.core.logging.DatabaseOutcome
import io.kotandem.core.logging.EventSink
import io.kotandem.core.logging.PoolChange
import io.kotandem.core.logging.SqlCall
import io.kotandem.core.logging.SqlFinished
import io.kotandem.core.logging.SqlOperation
import io.kotandem.core.logging.TransactionFinished
import io.kotandem.core.logging.TransactionStatus
import io.kotandem.data.error.TransactionTimeout
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException

/** 只读 SQL 拦截器。回调必须线程安全且不阻塞，不持有驱动或继续执行 SQL 的权限。 */
interface SqlInterceptor {
    /** 按注册顺序执行，无法获得参数值。 */
    fun before(call: SqlCall) {}

    /** 无论成功、异常或取消，均按注册逆序通知。 */
    fun after(event: SqlFinished) {}
}

/** 配置数据库事件与拦截器。默认只记录慢 SQL、失败和回滚详情，普通操作仍累计指标。 */
class SqlTelemetry(
    private val events: EventSink,
    private val slowQueryMillis: Long = 200,
    private val logStatements: Boolean = false,
    internal val traceTransactions: Boolean = false,
    interceptors: List<SqlInterceptor> = emptyList(),
) {
    private val hooks = interceptors.toList()
    private val reversed = hooks.asReversed()
    private val operations = SqlOperation.entries.associateBy { it.name }

    init {
        require(slowQueryMillis in 0..Int.MAX_VALUE.toLong())
    }

    internal fun record(event: DatabaseEvent) {
        try {
            events.record(event)
        } catch (_: Exception) {
            // 出口故障不能替换驱动异常或改变已确认的提交结果。出口负责自身的故障计数。
        }
    }

    private inline fun notify(list: List<SqlInterceptor>, callback: (SqlInterceptor) -> Unit) {
        for (hook in list) {
            try {
                callback(hook)
            } catch (_: Exception) {
                record(PoolChange.INTERCEPTOR_FAILED)
            }
        }
    }

    internal fun describe(sql: String, parameters: Int, trace: TransactionTrace?, depth: Int): SqlCall {
        // 生成语句直接匹配带分隔符的关键字，其他写法仍按原有首词规则分类。
        val operation = when {
            sql.startsWith("SELECT ") -> SqlOperation.SELECT
            sql.startsWith("UPDATE ") -> SqlOperation.UPDATE
            sql.startsWith("INSERT ") -> SqlOperation.INSERT
            else -> classify(sql)
        }
        return SqlCall(operation, parameters, trace?.id, depth)
    }

    private fun classify(sql: String): SqlOperation {
        val start = sql.indexOfFirst { !it.isWhitespace() }
        var end = start
        if (start >= 0) while (end < sql.length && end - start < 7 && sql[end].isLetter()) end++
        val operation = if (end > start) operations[sql.substring(start, end).uppercase()] else null
        return operation ?: SqlOperation.OTHER
    }

    internal fun before(call: SqlCall) = notify(hooks) { it.before(call) }

    internal fun after(call: SqlCall, micros: Long, outcome: DatabaseOutcome) {
        val slow = slowQueryMillis > 0 && micros >= slowQueryMillis * 1000
        val event = SqlFinished(call, micros, outcome, slow, logStatements || slow || outcome != DatabaseOutcome.SUCCESS)
        notify(reversed) { it.after(event) }
        record(event)
    }
}

/** 物理事务共享追踪编号和单调时钟，保存点只增加深度。 */
internal class TransactionTrace(
    val telemetry: SqlTelemetry,
    val clock: TimeSource,
    private val parent: Long?,
) {
    @OptIn(ExperimentalAtomicApi::class)
    val id = transactionSequence.addAndFetch(1L)

    fun finish(start: TimeMark, depth: Int, status: TransactionStatus, outcome: DatabaseOutcome) {
        telemetry.record(TransactionFinished(
            id, parent, depth, status, outcome, start.elapsedNow().inWholeMicroseconds,
            telemetry.traceTransactions || outcome != DatabaseOutcome.SUCCESS,
        ))
    }
}

@OptIn(ExperimentalAtomicApi::class)
private val transactionSequence = AtomicLong(0L)

internal fun Throwable.databaseOutcome(): DatabaseOutcome = when (this) {
    is TransactionTimeout, is TimeoutCancellationException -> DatabaseOutcome.TIMEOUT
    is CancellationException -> DatabaseOutcome.CANCELLED
    else -> DatabaseOutcome.FAILURE
}

internal inline fun <T> SqlTelemetry?.measure(
    clock: TimeSource,
    sql: String,
    parameters: Int,
    trace: TransactionTrace?,
    depth: Int,
    execute: () -> T,
): T {
    if (this == null) return execute()
    val call = describe(sql, parameters, trace, depth)
    before(call)
    val start = clock.markNow()
    var outcome = DatabaseOutcome.SUCCESS
    try {
        return execute()
    } catch (failure: Throwable) {
        outcome = failure.databaseOutcome()
        throw failure
    } finally {
        after(call, start.elapsedNow().inWholeMicroseconds, outcome)
    }
}
