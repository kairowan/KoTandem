package io.kotandem.data.transaction

import io.kotandem.core.health.HealthCheck
import io.kotandem.core.health.HealthResult
import io.kotandem.core.health.HealthStatus
import io.kotandem.core.health.healthCheck
import io.kotandem.data.dialect.SqlDialect
import io.kotandem.data.statement.SqlParameter
import io.kotandem.data.statement.SqlRow
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/**
 * Project Name: KoTandem
 * Class Name: CrossDataSourceTransactionException
 * Description: 表示调用试图在已经占用连接的事务中隐式切换到其他路由或副本。
 */
class CrossDataSourceTransactionException internal constructor() :
    IllegalStateException("Cannot switch data source inside an active transaction")

private val transactionOwnerKey = object : CoroutineContext.Key<TransactionOwner> {}

/** 标记当前协程实际用于事务的数据库连接池，由内置连接池在业务块内安装。 */
internal class TransactionOwner(val database: Database) : AbstractCoroutineContextElement(transactionOwnerKey)

internal suspend fun currentTransactionOwner(): Database? = currentCoroutineContext()[transactionOwnerKey]?.database

/**
 * 在一个主库和零个或多个只读副本之间显式路由，默认事务始终委托主库。
 *
 * 实现 [Database] 的 [transaction]、[withSession] 与 [stream] 等入口全部走主库；
 * 只有调用方显式选择 [read] 或 [forRead] 才访问副本，不解析 SQL 判断是否可读。
 * [forRead] 在没有副本时回退主库，有副本时按顺序轮转。副本通常异步复制：刚提交的数据可能
 * 尚不可见，多个副本之间也可能不一致。要求读己之所写、强一致或写入后立即读取时，请使用
 * [write]、[forWrite] 或主库；副本不可用或查询失败时直接向调用方传播异常，不静默改投主库。
 *
 * 副本连接与主库共享同一结构，但不保证共享事务、锁或快照；不得把主库事务中的会话交给副本。
 * 本类型接管传入 [Database] 的生命周期，[close] 会依次关闭主库和全部唯一副本，首次调用汇总
 * 全部关闭失败，后续调用直接返回。
 */
class DatabaseRouting(
    primary: Database,
    replicas: List<Database> = emptyList(),
) : Database by primary {
    private val primary = primary
    private val replicas = replicas.toList()
    private val databases = (listOf(primary) + this.replicas).uniqueByIdentity()
    private val nextRead = MutableStateFlow(0L)
    private val closeLock = Mutex()
    private var closed = false
    private val readAccess: Database = RoutedAccess(readOnly = true)
    private val writeAccess: Database = RoutedAccess(readOnly = false)

    /** 返回写入口；真正开始操作时仍位于本路由主库或活动事务内检查失败。 */
    fun forWrite(): Database = writeAccess

    /** 返回本次读取使用的数据库；没有副本时回退主库，否则按调用顺序轮转副本。 */
    fun forRead(): Database = readAccess

    /**
     * 在本次选择的数据库上按默认传播执行只读用途的代码块，不检查代码块实际发出的语句。
     * 没有副本时与主库的默认事务语义一致，同一连接池已有事务时会加入该事务。
     */
    suspend fun <T> read(block: suspend SqlSession.() -> T): T = forRead().transaction(block)

    /** 在主库上按默认传播执行写事务；需要事务选项时使用 [forWrite]。 */
    suspend fun <T> write(block: suspend SqlSession.() -> T): T = forWrite().transaction(block)

    private suspend fun select(readOnly: Boolean): Database {
        val active = currentTransactionOwner()
        if (active != null) {
            if (databases.none { it === active }) throw CrossDataSourceTransactionException()
            if (!readOnly && active !== primary) throw CrossDataSourceTransactionException()
            return active
        }
        if (!readOnly || replicas.isEmpty()) return primary
        val index = nextRead.updateAndGet { it + 1 } - 1
        return replicas[(index % replicas.size).toInt()]
    }

    /**
     * Project Name: KoTandem
     * Class Name: RoutedAccess
     * Description: 在每次事务或流式读取开始时选择实际连接池，使活动事务固定并拒绝隐式跨路由。
     */
    private inner class RoutedAccess(private val readOnly: Boolean) : Database {
        override val dialect: SqlDialect get() = primary.dialect

        override suspend fun <T> transaction(block: suspend SqlSession.() -> T): T =
            select(readOnly).transaction(block)

        override suspend fun <T> transaction(
            propagation: Propagation,
            isolation: Isolation,
            timeoutMillis: Long,
            block: suspend SqlSession.() -> T,
        ): T = select(readOnly).transaction(propagation, isolation, timeoutMillis, block)

        override suspend fun close() {
            throw UnsupportedOperationException("Routed database access cannot be closed directly")
        }

        override fun stream(
            sql: String,
            vararg parameters: SqlParameter,
            batchSize: Int,
            maxRows: Long,
            timeoutMillis: Long,
        ): Flow<SqlRow> = flow {
            emitAll(
                select(readOnly).stream(
                    sql, *parameters, batchSize = batchSize, maxRows = maxRows, timeoutMillis = timeoutMillis,
                ),
            )
        }
    }

    /** 关闭主库和全部唯一副本；首次调用汇总全部失败，之后的调用不再重复关闭。 */
    override suspend fun close() {
        closeLock.lock()
        try {
            if (closed) return
            closed = true
            // 在不可取消区收集失败，回到当前协程再抛出，避免异常跨 withContext 时丢失 suppressed。
            val failure = withContext(NonCancellable) { closeAll(databases) }
            failure?.let { throw it }
        } finally {
            closeLock.unlock()
        }
    }

    private fun List<Database>.uniqueByIdentity(): List<Database> {
        val result = mutableListOf<Database>()
        for (database in this) if (result.none { it === database }) result.add(database)
        return result
    }
}

/**
 * 按应用内名称登记数据源及其主库、只读副本，并统一管理它们的关闭生命周期。
 *
 * 名称只接受小写字母、数字、下划线和短横线，首字符须为字母，最长 64 字符；重名和已关闭后的
 * 登记会被拒绝。注册表只保存 [Database] 端口，不保存连接串、主机、密码或驱动配置，错误消息
 * 也只包含数据源名称。登记和查询应在启动阶段完成，登记表本身不支持并发写入；[close] 可重复
 * 调用，首次调用关闭全部路由并汇总失败，后续调用直接返回。
 */
class DataSourceRegistry {
    private val routes = LinkedHashMap<String, DatabaseRouting>()
    private val closeLock = Mutex()
    private var closed = false

    /** 登记一个命名数据源；[primary] 与 [replicas] 的所有权转交本注册表，重名时拒绝。 */
    fun register(name: String, primary: Database, replicas: List<Database> = emptyList()) {
        validateName(name)
        check(!closed) { "Data source registry is closed" }
        require(name !in routes) { "Duplicate data source: $name" }
        routes[name] = DatabaseRouting(primary, replicas)
    }

    /** 返回该名称的路由入口；名称未登记时抛出异常。 */
    fun routing(name: String): DatabaseRouting {
        validateName(name)
        return routes[name] ?: error("Unknown data source: $name")
    }

    /** 返回该数据源的写入数据库，始终是主库。 */
    fun forWrite(name: String): Database = routing(name).forWrite()

    /** 返回该数据源本次读取使用的数据库；无副本时回退主库。 */
    fun forRead(name: String): Database = routing(name).forRead()

    /** 在指定数据源的写入口开启事务。 */
    suspend fun <T> write(name: String, block: suspend SqlSession.() -> T): T = routing(name).write(block)

    /** 在指定数据源显式选择的读入口开启事务。 */
    suspend fun <T> read(name: String, block: suspend SqlSession.() -> T): T = routing(name).read(block)

    /** 返回按登记顺序排列的数据源名称快照。 */
    fun names(): List<String> = routes.keys.toList()

    /** 关闭全部已登记数据源；首次调用汇总所有失败，闭锁后不重复关闭。 */
    suspend fun close() {
        closeLock.lock()
        try {
            if (closed) return
            closed = true
            val snapshot = routes.values.toList()
            val failure = withContext(NonCancellable) {
                var failure: Throwable? = null
                for (route in snapshot) {
                    try {
                        route.close()
                    } catch (error: Throwable) {
                        if (failure == null) failure = error else failure.addSuppressed(error)
                    }
                }
                failure
            }
            failure?.let { throw it }
        } finally {
            closeLock.unlock()
        }
    }

    private fun validateName(name: String) {
        require(name.matches(NAME_PATTERN)) { "Invalid data source name" }
    }
}

private val NAME_PATTERN = Regex("[a-z][a-z0-9_-]{0,63}")

/**
 * 为注册表中的每个数据源创建独立的 readiness 健康检查；检查在主库执行 `SELECT 1`。
 * 名称中的 `-` 规范化为 `_`；检查失败只返回 DOWN，不回传驱动异常文本。
 */
fun DataSourceRegistry.healthChecks(prefix: String = "database"): List<HealthCheck> {
    require(prefix.matches(Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,31}"))) { "Invalid data source health prefix" }
    return names().map { name ->
        healthCheck("$prefix.${name.replace('-', '_')}") {
            try {
                routing(name).forWrite().withSession { query("SELECT 1") }
                HealthResult(HealthStatus.UP)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Throwable) {
                HealthResult(HealthStatus.DOWN)
            }
        }
    }
}

private suspend fun closeAll(databases: List<Database>): Throwable? {
    var failure: Throwable? = null
    for (database in databases) {
        try {
            database.close()
        } catch (error: Throwable) {
            if (failure == null) failure = error else failure.addSuppressed(error)
        }
    }
    return failure
}
