package io.kotandem.core.logging

/** 数据库事件只携带固定枚举和数值，禁止传入原始语句、异常、结果或参数值。 */
sealed interface DatabaseEvent : RuntimeEvent

/** 无法由首词安全分类的语句统一归入 OTHER。 */
enum class SqlOperation { SELECT, INSERT, UPDATE, DELETE, WITH, OTHER }

/** 单次驱动调用或事务业务块的退出原因。 */
enum class DatabaseOutcome { SUCCESS, FAILURE, CANCELLED, TIMEOUT }

/** 拦截前可见的字段，独立单语句主键读取没有显式事务编号。 */
data class SqlCall(
    val operation: SqlOperation,
    val parameterCount: Int,
    val transactionId: Long?,
    val depth: Int,
)

/** 单次 SQL 的驱动耗时，不含排队、拦截器和业务映射。 */
data class SqlFinished(
    val call: SqlCall,
    val durationMicros: Long,
    val outcome: DatabaseOutcome,
    val slow: Boolean,
    val log: Boolean,
) : DatabaseEvent

/** 将提交结果不明与确认回滚分开，保存点释放不视为提交。 */
enum class TransactionStatus {
    COMMITTED, ROLLED_BACK, BEGIN_FAILED, COMMIT_UNKNOWN, ROLLBACK_FAILED,
    SAVEPOINT_RELEASED, SAVEPOINT_ROLLED_BACK, SAVEPOINT_FAILED,
}

/** ID 在进程内生成，独立事务通过父编号与外层关联，保存点复用事务编号。 */
data class TransactionFinished(
    val transactionId: Long,
    val parentId: Long?,
    val depth: Int,
    val status: TransactionStatus,
    val outcome: DatabaseOutcome,
    val durationMicros: Long,
    val log: Boolean,
) : DatabaseEvent

/** 高频变化只更新计数器，不逐条写日志。 */
enum class PoolChange : DatabaseEvent {
    WAITING, RELEASED, OPENED, RETIRED, OPEN_FAILED, IDLE_ADDED, IDLE_REMOVED, INTERCEPTOR_FAILED,
}

/** 启动时登记容量，关闭时扣除，同一出口可汇总多个连接池。 */
data class PoolCapacity(val delta: Int) : DatabaseEvent

/** 等待连接名额的耗时和结果，不含建连、检查连接与业务 SQL。 */
data class PoolWait(val durationMicros: Long, val outcome: DatabaseOutcome) : DatabaseEvent
