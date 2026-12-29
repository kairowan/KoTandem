package io.kotandem.data.pool

import io.kotandem.core.logging.DatabaseOutcome
import io.kotandem.core.logging.TransactionStatus
import io.kotandem.data.dialect.SqlDialect
import io.kotandem.data.statement.SqlParameter
import io.kotandem.data.statement.SqlResult
import io.kotandem.data.statement.TransactionTrace
import io.kotandem.data.statement.databaseOutcome
import io.kotandem.data.statement.measure
import io.kotandem.data.transaction.Isolation
import io.kotandem.data.transaction.SavepointConnection
import io.kotandem.data.transaction.SqlConnection
import io.kotandem.data.transaction.SqlSession
import io.kotandem.data.transaction.TypedSqlConnection
import io.kotandem.data.transaction.awaitFetch
import io.kotandem.data.transaction.awaitQuery
import io.kotandem.data.transaction.awaitRelease
import io.kotandem.data.transaction.awaitRollbackTo
import io.kotandem.data.transaction.awaitSavepoint
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job

/** 每个连接池持有独立的上下文键，保存点内临时替换当前会话。 */
internal class TransactionBinding(key: CoroutineContext.Key<TransactionBinding>) : AbstractCoroutineContextElement(key) {
    var session: TransactionSession? = null
    var retire = false
    var afterCommit: List<suspend () -> Unit> = emptyList()
}

/** 将回滚标志限定在当前物理事务或保存点，防止外层会话绕过内层边界。 */
internal class TransactionSession(
    private val connection: SqlConnection,
    private val binding: TransactionBinding,
    private val owner: Job,
    val isolation: Isolation,
    private val checkDeadline: () -> Unit,
    val trace: TransactionTrace?,
    override val dialect: SqlDialect,
    private val depth: Int = 0,
) : SqlSession {
    private var rollbackOnly = false
    private var afterCommitActions: MutableList<suspend () -> Unit>? = null

    private fun actions(): MutableList<suspend () -> Unit> =
        afterCommitActions ?: mutableListOf<suspend () -> Unit>().also { afterCommitActions = it }

    suspend fun checkOwner() {
        check(currentCoroutineContext().job === owner && binding.session === this) {
            "Session used outside its transaction"
        }
        check(!rollbackOnly) { "Transaction marked for rollback" }
        owner.ensureActive()
        checkDeadline()
    }

    suspend fun <T> run(block: suspend SqlSession.() -> T): T {
        val previous = binding.session
        binding.session = this
        try {
            checkOwner()
            val result = block()
            checkOwner()
            return result
        } finally {
            binding.session = previous
        }
    }

    override suspend fun <T> withSession(block: suspend SqlSession.() -> T): T {
        checkOwner()
        return try {
            block()
        } catch (error: Throwable) {
            rollbackOnly = true
            throw error
        }
    }

    suspend fun <T> nested(block: suspend SqlSession.() -> T): T {
        val driver = connection as? SavepointConnection ?: error("Savepoints unavailable")
        val level = depth + 1
        val child = TransactionSession(driver, binding, owner, isolation, checkDeadline, trace, dialect, level)
        val start = trace?.clock?.markNow()
        var status = TransactionStatus.SAVEPOINT_FAILED
        var outcome = DatabaseOutcome.SUCCESS
        try {
            return savepoint(driver, level, child, block) { status = it }
        } catch (error: Throwable) {
            outcome = error.databaseOutcome()
            throw error
        } finally {
            if (start != null) trace.finish(start, level, status, outcome)
        }
    }

    private suspend fun <T> savepoint(
        driver: SavepointConnection,
        level: Int,
        child: TransactionSession,
        block: suspend SqlSession.() -> T,
        completed: (TransactionStatus) -> Unit,
    ): T {
        // 创建或释放失败时，不能再保证数据库与本地的保存点层级一致。
        try {
            driver.awaitSavepoint(level)
        } catch (error: Throwable) {
            rollbackOnly = true
            throw error
        }
        val result = try {
            child.run(block)
        } catch (error: Throwable) {
            try {
                driver.awaitRollbackTo(level)
                driver.awaitRelease(level)
                completed(TransactionStatus.SAVEPOINT_ROLLED_BACK)
            } catch (cleanup: Throwable) {
                rollbackOnly = true
                error.addSuppressed(cleanup)
            }
            throw error
        }
        try {
            driver.awaitRelease(level)
            child.afterCommitActions?.let { nested ->
                if (afterCommitActions == null) afterCommitActions = nested else actions().addAll(nested)
                child.afterCommitActions = null
            }
            completed(TransactionStatus.SAVEPOINT_RELEASED)
        } catch (error: Throwable) {
            rollbackOnly = true
            throw error
        }
        return result
    }

    override suspend fun query(sql: String, vararg parameters: String?): List<List<String?>> {
        checkOwner()
        val values = parameters.asList()
        val typed = connection as? TypedSqlConnection
        if (typed != null) {
            val parametersTyped = values.map { SqlParameter.text(it) }
            if (trace == null) return typed.queryTyped(sql, parametersTyped)
            return trace.telemetry.measure(trace.clock, sql, values.size, trace, depth) {
                typed.queryTyped(sql, parametersTyped)
            }
        }
        if (trace == null) return connection.awaitQuery(sql, values)
        return trace.telemetry.measure(trace.clock, sql, values.size, trace, depth) { connection.awaitQuery(sql, values) }
    }

    override suspend fun fetch(sql: String, vararg parameters: SqlParameter): SqlResult {
        checkOwner()
        val values = parameters.map { it.encoded }
        val typed = connection as? TypedSqlConnection
        if (typed != null) {
            val typedParameters = parameters.toList()
            if (trace == null) return typed.fetchTyped(sql, typedParameters)
            return trace.telemetry.measure(trace.clock, sql, values.size, trace, depth) {
                typed.fetchTyped(sql, typedParameters)
            }
        }
        if (trace == null) return connection.awaitFetch(sql, values)
        return trace.telemetry.measure(trace.clock, sql, values.size, trace, depth) { connection.awaitFetch(sql, values) }
    }

    override suspend fun execute(sql: String, vararg parameters: SqlParameter): Int {
        checkOwner()
        val values = parameters.map { it.encoded }
        val typed = connection as? TypedSqlConnection
            ?: throw UnsupportedOperationException("Statement execution unavailable")
        val typedParameters = parameters.toList()
        if (trace == null) return typed.executeTyped(sql, typedParameters)
        return trace.telemetry.measure(trace.clock, sql, values.size, trace, depth) {
            typed.executeTyped(sql, typedParameters)
        }
    }

    override suspend fun afterCommit(action: suspend () -> Unit) {
        checkOwner()
        actions().add(action)
    }

    /** 提交成功后一次性取得所有登记动作，并阻止后续重复执行。 */
    internal fun takeAfterCommitActions(): List<suspend () -> Unit> =
        afterCommitActions.orEmpty().also { afterCommitActions = null }
}
