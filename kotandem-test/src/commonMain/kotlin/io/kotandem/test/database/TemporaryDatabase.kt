package io.kotandem.test.database

import io.kotandem.data.dialect.PostgresDialect
import io.kotandem.data.dialect.SqlDialect
import io.kotandem.data.error.AfterCommitFailed
import io.kotandem.data.statement.SqlParameter
import io.kotandem.data.statement.SqlResult
import io.kotandem.data.transaction.Database
import io.kotandem.data.transaction.Isolation
import io.kotandem.data.transaction.Propagation
import io.kotandem.data.transaction.SqlSession
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

/** 记录测试数据库收到的一条 SQL 语句及其位置参数快照。 */
data class RecordedSqlStatement(
    val sql: String,
    val parameters: List<String?>,
)

/** 记录测试数据库的事务生命周期事件，用于断言提交、回滚和保存点语义。 */
enum class RecordedTransactionEvent {
    BEGIN,
    COMMIT,
    ROLLBACK,
    SAVEPOINT,
    ROLLBACK_TO_SAVEPOINT,
    RELEASE_SAVEPOINT,
}

/**
 * 面向单元测试的轻量内存数据库替身，无需外部数据库即可验证事务传播（REQUIRED / NESTED / REQUIRES_NEW）、
 * 保存点、afterCommit 回调以及生成的 SQL 与参数绑定。
 */
class RecordingDatabase(
    override val dialect: SqlDialect = PostgresDialect,
    private val responder: (sql: String, parameters: List<String?>) -> SqlResult = { _, _ ->
        SqlResult(emptyList(), emptyList())
    },
) : Database {
    private val bindingKey = object : CoroutineContext.Key<ActiveTransaction> {}
    private val recordedStatements = mutableListOf<RecordedSqlStatement>()
    private val recordedEvents = mutableListOf<RecordedTransactionEvent>()
    private var closed = false

    /** 按执行顺序返回已记录的全部 SQL 语句和参数。 */
    val statements: List<RecordedSqlStatement> get() = recordedStatements.toList()

    /** 按执行顺序返回事务开始、提交、回滚与保存点事件。 */
    val events: List<RecordedTransactionEvent> get() = recordedEvents.toList()

    /** 已成功提交的物理事务数量。 */
    val committedCount: Int get() = recordedEvents.count { it == RecordedTransactionEvent.COMMIT }

    /** 已回滚的物理事务数量。 */
    val rolledBackCount: Int get() = recordedEvents.count { it == RecordedTransactionEvent.ROLLBACK }

    /** 清空历史记录以便在同一实例上开展下一组断言。 */
    fun reset() {
        recordedStatements.clear()
        recordedEvents.clear()
    }

    override suspend fun <T> transaction(block: suspend SqlSession.() -> T): T =
        transaction(Propagation.REQUIRED, Isolation.DEFAULT, 0, block)

    override suspend fun <T> transaction(
        propagation: Propagation,
        isolation: Isolation,
        timeoutMillis: Long,
        block: suspend SqlSession.() -> T,
    ): T {
        check(!closed) { "RecordingDatabase is closed" }
        require(timeoutMillis >= 0) { "Invalid transaction timeout" }
        val active = currentCoroutineContext()[bindingKey]
        if (active != null && propagation != Propagation.REQUIRES_NEW) {
            require(isolation == Isolation.DEFAULT || isolation == active.isolation) { "Conflicting isolation" }
            require(timeoutMillis == 0L) { "Cannot change the outer transaction timeout" }
            if (propagation == Propagation.NESTED) {
                recordedEvents.add(RecordedTransactionEvent.SAVEPOINT)
                val nestedCallbacks = mutableListOf<suspend () -> Unit>()
                val nestedSession = RecordingSession(active.isolation, nestedCallbacks)
                return try {
                    val value = nestedSession.block()
                    recordedEvents.add(RecordedTransactionEvent.RELEASE_SAVEPOINT)
                    active.afterCommit.addAll(nestedCallbacks)
                    value
                } catch (error: Throwable) {
                    recordedEvents.add(RecordedTransactionEvent.ROLLBACK_TO_SAVEPOINT)
                    throw error
                }
            }
            return active.session.block()
        }
        val callbacks = mutableListOf<suspend () -> Unit>()
        val session = RecordingSession(isolation, callbacks)
        val binding = ActiveTransaction(bindingKey, isolation, session, callbacks)
        recordedEvents.add(RecordedTransactionEvent.BEGIN)
        val result = try {
            withContext(binding) {
                session.block()
            }.also {
                recordedEvents.add(RecordedTransactionEvent.COMMIT)
            }
        } catch (error: Throwable) {
            recordedEvents.add(RecordedTransactionEvent.ROLLBACK)
            throw error
        }
        runAfterCommit(callbacks)
        return result
    }

    override suspend fun close() {
        closed = true
    }

    private suspend fun runAfterCommit(callbacks: List<suspend () -> Unit>) {
        var failure: Throwable? = null
        for (callback in callbacks) {
            try {
                callback()
            } catch (error: Throwable) {
                if (failure == null) failure = error else failure.addSuppressed(error)
            }
        }
        if (failure != null) throw AfterCommitFailed(failure)
    }

    /**
     * Project Name: KoTandem
     * Class Name: ActiveTransaction
     * Description: 在当前协程上下文中绑定活动事务会话、隔离级别与提交后回调队列。
     */
    private class ActiveTransaction(
        key: CoroutineContext.Key<ActiveTransaction>,
        val isolation: Isolation,
        val session: RecordingSession,
        val afterCommit: MutableList<suspend () -> Unit>,
    ) : AbstractCoroutineContextElement(key)

    /**
     * Project Name: KoTandem
     * Class Name: RecordingSession
     * Description: 在活动内存事务内记录每次 SQL 查询并转发给测试桩响应器。
     */
    private inner class RecordingSession(
        val isolation: Isolation,
        private val callbacks: MutableList<suspend () -> Unit>,
    ) : SqlSession {
        override val dialect: SqlDialect get() = this@RecordingDatabase.dialect

        override suspend fun query(sql: String, vararg parameters: String?): List<List<String?>> {
            check(!closed) { "RecordingDatabase is closed" }
            val params = parameters.toList()
            recordedStatements.add(RecordedSqlStatement(sql, params))
            return responder(sql, params).values
        }

        override suspend fun fetch(sql: String, vararg parameters: SqlParameter): SqlResult {
            check(!closed) { "RecordingDatabase is closed" }
            val params = parameters.map { it.encoded }
            recordedStatements.add(RecordedSqlStatement(sql, params))
            return responder(sql, params)
        }

        override suspend fun execute(sql: String, vararg parameters: SqlParameter): Int {
            check(!closed) { "RecordingDatabase is closed" }
            val params = parameters.map { it.encoded }
            recordedStatements.add(RecordedSqlStatement(sql, params))
            return responder(sql, params).values.size
        }

        override suspend fun afterCommit(action: suspend () -> Unit) {
            callbacks.add(action)
        }
    }
}

/** 创建临时内存记录数据库并交给 [block] 使用，退出时自动关闭。 */
suspend fun <T> withRecordingDatabase(
    dialect: SqlDialect = PostgresDialect,
    responder: (sql: String, parameters: List<String?>) -> SqlResult = { _, _ ->
        SqlResult(emptyList(), emptyList())
    },
    block: suspend (RecordingDatabase) -> T,
): T {
    val database = RecordingDatabase(dialect, responder)
    try {
        return block(database)
    } finally {
        database.close()
    }
}
