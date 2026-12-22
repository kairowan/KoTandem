package io.kotandem.data.error

/** 数据层公开的稳定故障类型，传输层按类型映射而不解析驱动消息；[invalidatesConnection] 决定是否回收物理连接。 */
sealed class DatabaseException(
    message: String,
    cause: Throwable? = null,
    val invalidatesConnection: Boolean = false,
) : Exception(message, cause)

/** 在连接池排队期限内没有取得名额；此时尚未占用或损坏物理连接。 */
class ConnectionAcquireTimeout(cause: Throwable? = null) :
    DatabaseException("Database connection wait timed out", cause)

/** 数据库无法建立连接、连接中断或服务明确不可用；连接必须淘汰。 */
class DatabaseUnavailable(cause: Throwable? = null) :
    DatabaseException("Database unavailable", cause, invalidatesConnection = true)

/** 本次事务或语句的显式执行期限已到，回滚完成后可检查并复用连接。 */
class TransactionTimeout(cause: Throwable? = null) :
    DatabaseException("Database transaction timed out", cause)

/** 提交阶段断线或结果缺失，事务是否已经生效未知，禁止自动重放普通写操作。 */
class CommitResultUnknown(cause: Throwable? = null) :
    DatabaseException("Database commit result unknown", cause, invalidatesConnection = true)

/** 约束冲突的稳定分类；只有唯一和检查类冲突可映射为业务可理解的错误。 */
enum class ConstraintKind { UNIQUE, FOREIGN_KEY, NOT_NULL, CHECK, OTHER }

/** 数据库约束拒绝写入，已回滚的事务可在检查连接状态后复用。 */
class ConstraintViolation(val kind: ConstraintKind, cause: Throwable? = null) :
    DatabaseException("Database constraint violated", cause)

/** 可重试的序列化冲突，必须由业务在确认事务回滚后重新执行整个事务。 */
class SerializationFailure(cause: Throwable? = null) :
    DatabaseException("Database serialization conflict", cause)

/** 数据库检测到死锁并回滚了当前事务，连接本身可继续使用。 */
class DeadlockDetected(cause: Throwable? = null) :
    DatabaseException("Database deadlock detected", cause)

/** 事务已经确认提交，但提交后回调失败；调用方不得因此回滚已经生效的写入或盲目重放。 */
class AfterCommitFailed(cause: Throwable) : Exception("After-commit callback failed", cause)
