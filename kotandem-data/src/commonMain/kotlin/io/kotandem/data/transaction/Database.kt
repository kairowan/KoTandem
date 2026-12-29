package io.kotandem.data.transaction

import io.kotandem.data.dialect.PostgresDialect
import io.kotandem.data.dialect.SqlDialect
import io.kotandem.data.statement.SqlParameter
import io.kotandem.data.statement.SqlResult
import io.kotandem.data.statement.SqlRow
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow

/** 生成仓储的执行上下文。内置连接池优先加入当前事务，独立主键查询可使用单语句事务。 */
interface RepositoryContext {
    /** 当前数据库使用的方言；旧的自定义上下文默认保持 PostgreSQL 兼容行为。 */
    val dialect: SqlDialect get() = PostgresDialect

    /** 在当前作用域内执行查询，禁止将借出的会话保存到外部。 */
    suspend fun <T> withSession(block: suspend SqlSession.() -> T): T

    /** 默认在会话内完成参数编码和结果映射，失败时沿用事务的回滚规则。 */
    suspend fun <T> readById(read: PrimaryKeyRead<T>): T = withSession { read.execute(this) }
}

/** 仅由表映射构造的单条主键查询，驱动不得用此入口执行任意 SQL。 */
class PrimaryKeyRead<T> internal constructor(
    val sql: String,
    val parameter: () -> SqlParameter,
    internal val decode: (SqlResult) -> T,
) {
    internal suspend fun execute(session: SqlSession): T = decode(session.fetch(sql, parameter()))
}

/** 支持用数据库隐式单语句事务读取主键的驱动，返回前须确认连接空闲。 */
interface SingleReadConnection : SqlConnection {
    /**
     * 仅供已空闲的独立主键读取。在池锁内同步检查，不能阻塞或变更连接。
     * 返回 true 须完成与复用检查等价的验证，并保证查询可在调用方调度器上非阻塞等待。
     */
    fun readyForReadOn(dispatcher: CoroutineDispatcher): Boolean = false


    fun readById(read: PrimaryKeyRead<*>): SqlResult
}

/** REQUIRED 加入当前事务，REQUIRES_NEW 另借连接，NESTED 在已有事务中创建保存点。 */
enum class Propagation { REQUIRED, REQUIRES_NEW, NESTED }

/** 新事务使用的隔离级别，DEFAULT 采用数据库默认值或继承外层设置。 */
enum class Isolation { DEFAULT, READ_COMMITTED, REPEATABLE_READ, SERIALIZABLE }

/** 由应用持有的事务入口，业务层不接触驱动和原生句柄。 */
interface Database : RepositoryContext {
    override suspend fun <T> withSession(block: suspend SqlSession.() -> T): T = transaction(block)

    /** 内置连接池在相同协程内复用事务，仅最外层提交。任一层抛错或提交前观察到取消时回滚。 */
    suspend fun <T> transaction(block: suspend SqlSession.() -> T): T

    /**
     * 在新事务中应用隔离级别和执行时限。零表示沿用连接池设置。
     * 加入外层或创建保存点时沿用外层时限，禁止重新设置时限或更改隔离级别。
     * 自定义实现必须显式支持非默认语义，避免静默降级。
     */
    suspend fun <T> transaction(
        propagation: Propagation = Propagation.REQUIRED,
        isolation: Isolation = Isolation.DEFAULT,
        timeoutMillis: Long = 0,
        block: suspend SqlSession.() -> T,
    ): T {
        require(propagation == Propagation.REQUIRED && isolation == Isolation.DEFAULT && timeoutMillis == 0L) {
            "Transaction options are unsupported by this database"
        }
        return transaction(block)
    }

    /** 停止借出并回收空闲连接，已借出的连接在归还时关闭。 */
    suspend fun close()

    /**
     * 流式读取查询结果并在释放驱动结果前逐行复制为独立的 [SqlRow]。默认实现明确拒绝，旧驱动无需改变。
     *
     * 返回冷流，每次 collect 重新执行 SQL，按自身列顺序读取；不加入当前事务，使用独立的只读事务和连接。
     * [batchSize] 是两次向消费者交付之间最多缓冲的行数；[maxRows] 是正常结束时最多发射的行数，0 时不执行查询。
     * 达到 [maxRows] 后驱动取消并排空服务器上的剩余结果，Flow 正常结束。
     * [timeoutMillis] 大于零时覆盖等待连接、读取与消费者处理的总时长，超时取消并排空后抛出 TransactionTimeout；
     * 零表示不增加客户端期限，连接上的服务端 statement_timeout 仍然生效。排空使用驱动自己的有界清理窗口，
     * 可能让实际耗时超过期限；无法确认排空的连接必须淘汰。
     * 当前协程带请求执行期限时，实现还把该期限与 [timeoutMillis] 取更短者。
     * 驱动复制列名并在结果列重名或行宽异常时失败；返回的 [SqlRow] 不持有驱动指针。
     * 消费者取消时先向服务器发取消并排空结果，再根据恢复检查决定复用或淘汰连接。
     */
    fun stream(
        sql: String,
        vararg parameters: SqlParameter,
        batchSize: Int = 64,
        maxRows: Long = Long.MAX_VALUE,
        timeoutMillis: Long = 0,
    ): Flow<SqlRow> = throw UnsupportedOperationException("Streaming queries unavailable")
}

/** 仅在当前事务协程中有效的查询端口，返回按列顺序复制的文本值。 */
interface SqlSession : RepositoryContext {
    override suspend fun <T> withSession(block: suspend SqlSession.() -> T): T = block()

    /** 绑定参数并保留结果列名，仅在事务作用域内调用。 */
    suspend fun fetch(sql: String, vararg parameters: SqlParameter): SqlResult =
        throw UnsupportedOperationException("Named SQL results unavailable")

    /** 执行一条由应用定义的语句。外部值必须单独绑定，禁止传入事务控制命令。 */
    suspend fun query(sql: String, vararg parameters: String?): List<List<String?>>

    /**
     * 在不返回行的写入语句上取得实际受影响的行数，不能与带 `RETURNING` 的查询混用。
     * 没有该能力的旧会话明确拒绝，避免把空结果误当成零行更新。
     */
    suspend fun execute(sql: String, vararg parameters: SqlParameter): Int =
        throw UnsupportedOperationException("Statement execution unavailable")

    /**
     * 登记仅在当前物理事务确认提交成功后执行一次的异步动作。
     * 回滚、提交失败则丢弃；回调运行时事务已结束，失败不能回滚或自动重放写入。
     */
    suspend fun afterCommit(action: suspend () -> Unit) {
        throw UnsupportedOperationException("After-commit callbacks unavailable")
    }
}

/** 驱动实现的同步连接。连接池在指定的阻塞调度器上串行调用每条连接。 */
interface SqlConnection : AutoCloseable {
    /** 复用前检查并清理独占的空闲连接。返回 false 时连接池将其替换，抛错则本次借用失败。 */
    fun prepareForReuse(): Boolean = true

    /** 开始事务。 */
    fun begin()

    /** 驱动只在支持所请求的隔离级别时才允许启动事务。 */
    fun begin(isolation: Isolation) {
        require(isolation == Isolation.DEFAULT) { "Unsupported transaction isolation" }
        begin()
    }

    /** 参数与 SQL 分开发送，保留 NULL，失败须抛异常。 */
    fun query(sql: String, parameters: List<String?>): List<List<String?>>

    /** 复制列元数据和所有文本值，旧驱动不支持时显式拒绝具名查询。 */
    fun fetch(sql: String, parameters: List<String?>): SqlResult =
        throw UnsupportedOperationException("Named SQL results unavailable")

    /** 确认提交成功，失败或结果不明时抛异常，调用方不得盲目重试。 */
    fun commit()

    /** 放弃当前事务，失败时保留原始业务异常。 */
    fun rollback()
}

/** 需要保留绑定参数类型的同步连接扩展，供不能用服务端占位符的数据库安全生成字面量。 */
interface TypedSqlConnection : SqlConnection {
    /** 执行查询并把原始类型参数交给驱动。 */
    fun queryTyped(sql: String, parameters: List<SqlParameter>): List<List<String?>>

    /** 执行具名查询并把原始类型参数交给驱动。 */
    fun fetchTyped(sql: String, parameters: List<SqlParameter>): SqlResult

    /** 执行带原始类型参数的写入语句并返回实际受影响的行数。 */
    fun executeTyped(sql: String, parameters: List<SqlParameter>): Int =
        throw UnsupportedOperationException("Statement execution unavailable")
}

/** 允许连接池按嵌套深度操作保存点，驱动负责生成固定格式的名称。 */
interface SavepointConnection : SqlConnection {
    /** 建立当前深度的保存点。 */
    fun savepoint(depth: Int)

    /** 撤销保存点之后的操作，保留保存点供释放。 */
    fun rollbackTo(depth: Int)

    /** 释放保存点，修改仍由最外层事务决定是否提交。 */
    fun release(depth: Int)
}

/**
 * 可选异步连接扩展：事务控制与查询通过挂起方法执行，让出线程而不是阻塞调度器上的驱动等待。
 * 默认方法委托 [SqlConnection] 的同步实现；只有显式实现本接口的连接才会被连接池选择。
 * 实现须在协程取消时向数据库发起取消并排空结果，使复用检查能判断连接是否仍然安全。
 */
interface AsyncSqlConnection : SqlConnection {
    /** 复用前检查；默认委托同步 [SqlConnection.prepareForReuse]。 */
    suspend fun prepareForReuseAsync(): Boolean = prepareForReuse()

    /** 开始事务；默认委托同步 [SqlConnection.begin]。 */
    suspend fun beginAsync(): Unit = begin()

    /** 以指定隔离级别开始事务；默认委托同步 [SqlConnection.begin]。 */
    suspend fun beginAsync(isolation: Isolation): Unit = begin(isolation)

    /** 绑定参数并返回全部行；默认委托同步 [SqlConnection.query]。 */
    suspend fun queryAsync(sql: String, parameters: List<String?>): List<List<String?>> = query(sql, parameters)

    /** 复制列元数据与全部文本值；默认委托同步 [SqlConnection.fetch]。 */
    suspend fun fetchAsync(sql: String, parameters: List<String?>): SqlResult = fetch(sql, parameters)

    /** 确认提交；默认委托同步 [SqlConnection.commit]。 */
    suspend fun commitAsync(): Unit = commit()

    /** 放弃当前事务；默认委托同步 [SqlConnection.rollback]。 */
    suspend fun rollbackAsync(): Unit = rollback()

    /** 独立主键读取；没有同步 [SingleReadConnection] 能力时显式拒绝。 */
    suspend fun readByIdAsync(read: PrimaryKeyRead<*>): SqlResult {
        val driver = this as? SingleReadConnection ?: error("Single primary key reads unavailable")
        return driver.readById(read)
    }

    /** 建立保存点；未实现 [SavepointConnection] 时显式拒绝。 */
    suspend fun savepointAsync(depth: Int) {
        val driver = this as? SavepointConnection ?: error("Savepoints unavailable")
        driver.savepoint(depth)
    }

    /** 撤销保存点之后的操作；未实现 [SavepointConnection] 时显式拒绝。 */
    suspend fun rollbackToAsync(depth: Int) {
        val driver = this as? SavepointConnection ?: error("Savepoints unavailable")
        driver.rollbackTo(depth)
    }

    /** 释放保存点；未实现 [SavepointConnection] 时显式拒绝。 */
    suspend fun releaseAsync(depth: Int) {
        val driver = this as? SavepointConnection ?: error("Savepoints unavailable")
        driver.release(depth)
    }
}

/** 连接池按连接能力选择挂起版本；旧驱动继续走同步方法。 */
internal suspend fun SqlConnection.awaitPrepareForReuse(): Boolean =
    if (this is AsyncSqlConnection) prepareForReuseAsync() else prepareForReuse()

/** 开始事务；异步连接等待挂起版本。 */
internal suspend fun SqlConnection.awaitBegin(isolation: Isolation) =
    if (this is AsyncSqlConnection) beginAsync(isolation) else begin(isolation)

/** 执行查询；异步连接等待挂起版本。 */
internal suspend fun SqlConnection.awaitQuery(sql: String, parameters: List<String?>): List<List<String?>> =
    if (this is AsyncSqlConnection) queryAsync(sql, parameters) else query(sql, parameters)

/** 读取具名结果；异步连接等待挂起版本。 */
internal suspend fun SqlConnection.awaitFetch(sql: String, parameters: List<String?>): SqlResult =
    if (this is AsyncSqlConnection) fetchAsync(sql, parameters) else fetch(sql, parameters)

/** 提交事务；异步连接等待挂起版本。 */
internal suspend fun SqlConnection.awaitCommit() =
    if (this is AsyncSqlConnection) commitAsync() else commit()

/** 回滚事务；异步连接等待挂起版本。 */
internal suspend fun SqlConnection.awaitRollback() =
    if (this is AsyncSqlConnection) rollbackAsync() else rollback()

/** 独立主键读取；异步连接等待挂起版本。 */
internal suspend fun SqlConnection.awaitReadById(read: PrimaryKeyRead<*>): SqlResult = when (this) {
    is AsyncSqlConnection -> readByIdAsync(read)
    is SingleReadConnection -> readById(read)
    else -> error("Single primary key reads unavailable")
}

/** 建立保存点；异步连接等待挂起版本。 */
internal suspend fun SavepointConnection.awaitSavepoint(depth: Int) =
    if (this is AsyncSqlConnection) savepointAsync(depth) else savepoint(depth)

/** 回滚到保存点；异步连接等待挂起版本。 */
internal suspend fun SavepointConnection.awaitRollbackTo(depth: Int) =
    if (this is AsyncSqlConnection) rollbackToAsync(depth) else rollbackTo(depth)

/** 释放保存点；异步连接等待挂起版本。 */
internal suspend fun SavepointConnection.awaitRelease(depth: Int) =
    if (this is AsyncSqlConnection) releaseAsync(depth) else release(depth)
