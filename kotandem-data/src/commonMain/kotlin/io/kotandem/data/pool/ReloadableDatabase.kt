package io.kotandem.data.pool

import io.kotandem.data.statement.SqlParameter
import io.kotandem.data.statement.SqlRow
import io.kotandem.data.transaction.Database
import io.kotandem.data.transaction.Isolation
import io.kotandem.data.transaction.PrimaryKeyRead
import io.kotandem.data.transaction.Propagation
import io.kotandem.data.transaction.SqlSession
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * 持有数据库生命周期，旧代上的事务和流全部退出后才关闭旧池。
 * 每次替换必须传递独立的新池。候选未通过校验时关闭候选，保留原池。
 */
class ReloadableDatabase(initial: Database, private val retirementFailed: () -> Unit) : Database {
    override val dialect = initial.dialect
    private val lock = Mutex()
    private val pin = object : CoroutineContext.Key<PoolBinding> {}
    private var current: PoolGeneration? = PoolGeneration(initial)

    suspend fun replace(candidate: Database, validate: suspend (Database) -> Unit) {
        lock.withLock { require(current?.database !== candidate) { "Expected an independent candidate" } }
        var committed = false
        try {
            require(candidate.dialect == dialect)
            validate(candidate)
            val old = lock.withLock {
                val previous = checkNotNull(current)
                current = PoolGeneration(candidate)
                committed = true
                previous.takeIf { it.users == 0 }
            }
            if (old != null) retire(old)
        } finally {
            if (!committed) retire(PoolGeneration(candidate))
        }
    }

    private suspend fun retire(generation: PoolGeneration) = withContext(NonCancellable) {
        try {
            generation.database.close()
        } catch (_: Exception) {
            // 交换已提交，报告旧池关闭失败不能改变本次交换的结果。
            runCatching { retirementFailed() }
        }
    }

    private suspend fun <T> borrow(block: suspend (Database) -> T): T {
        currentCoroutineContext()[pin]?.let { return block(it.database) }
        val generation = lock.withLock { checkNotNull(current).also { it.users++ } }
        try {
            return block(generation.database)
        } finally {
            withContext(NonCancellable) {
                val drained = lock.withLock { --generation.users == 0 && generation !== current }
                if (drained) retire(generation)
            }
        }
    }

    override suspend fun <T> transaction(block: suspend SqlSession.() -> T): T =
        transaction(Propagation.REQUIRED, Isolation.DEFAULT, 0, block)

    override suspend fun <T> transaction(
        propagation: Propagation,
        isolation: Isolation,
        timeoutMillis: Long,
        block: suspend SqlSession.() -> T,
    ): T = borrow { database ->
        if (currentCoroutineContext()[pin] != null) database.transaction(propagation, isolation, timeoutMillis, block)
        else withContext(PoolBinding(pin, database)) { database.transaction(propagation, isolation, timeoutMillis, block) }
    }

    override suspend fun <T> readById(read: PrimaryKeyRead<T>): T = borrow { it.readById(read) }

    override fun stream(
        sql: String,
        vararg parameters: SqlParameter,
        batchSize: Int,
        maxRows: Long,
        timeoutMillis: Long,
    ): Flow<SqlRow> = flow {
        borrow { emitAll(it.stream(sql, *parameters, batchSize = batchSize, maxRows = maxRows, timeoutMillis = timeoutMillis)) }
    }

    override suspend fun close() {
        val old = lock.withLock {
            val previous = current
            current = null
            previous?.takeIf { it.users == 0 }
        }
        if (old != null) retire(old)
    }
}

/** 借用计数只在持有入口锁时访问。 */
private class PoolGeneration(val database: Database, var users: Int = 0)

/** 将嵌套事务固定到最外层事务已经借用的池。 */
private class PoolBinding(key: CoroutineContext.Key<*>, val database: Database) : AbstractCoroutineContextElement(key)
