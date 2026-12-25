package io.kotandem.contract.declarative

/** 声明式限流的隔离维度；CUSTOM 由服务方法 key 模板展开自定义维度。 */
enum class RateLimitScope { USER, PROCEDURE, CUSTOM }

/** 标记可缓存的挂起服务方法；key 模板必须引用全部参数，名称同时界定缓存失效作用域。 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.SOURCE)
annotation class Cacheable(
    val name: String,
    val key: String,
    val ttlSeconds: Int,
)

/** 标记业务返回后需要失效的缓存键；afterCommit 为 true 时在当前事务提交后失效。 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.SOURCE)
annotation class CacheEvict(
    val name: String,
    val key: String,
    val afterCommit: Boolean = true,
)

/** 标记按固定窗口限流的挂起服务方法；scope 为 CUSTOM 时必须提供非空 key 模板。 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.SOURCE)
annotation class RateLimit(
    val requests: Int,
    val periodSeconds: Int,
    val scope: RateLimitScope = RateLimitScope.USER,
    val key: String = "",
)

/** 标记审计动作与稳定资源类型；事件只记录稳定字段，不记录参数值或响应正文。 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.SOURCE)
annotation class Audit(
    val action: String,
    val resource: String,
)

/**
 * 标记业务方法返回后向实时主题发布的变更；`topic` 支持固定名或参数模板（如 `"order:{id}"`），
 * `afterCommit = true` 时仅在当前 SQL 事务提交成功后发布，回滚不触发推送。
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.SOURCE)
annotation class PublishChange(
    val topic: String,
    val afterCommit: Boolean = true,
)

/**
 * 标记由调度器按 Cron 日历触发的无参数挂起服务方法；方法必须返回 Unit。
 *
 * 扫描登记包生成注册器时，默认任务 ID 为“服务全限定名.方法名”，非空 jobId 会整体覆盖它；
 * 方法抛出的异常与取消原样交给调度器分类、重试和取消，不在生成代码中吞掉。
 * 默认值与 scheduler 的 JobPolicy 对齐，timeoutMillis 和 maxRetryDelayMillis 的 0 表示不设上限，
 * 生成器会分别映射为 JobPolicy.timeoutMillis = null 与 maxRetryDelayMillis = null。
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.SOURCE)
annotation class Scheduled(
    /** 5 或 6 段 Cron 表达式，例如 "0 0 3 * * *" 表示每天本地时间 03:00:00。 */
    val cron: String,
    /** Cron 的固定 UTC 偏移分钟数（UTC+8 为 480），范围 -1080..1080。 */
    val utcOffsetMinutes: Int = 0,
    /** 非空时整体覆盖默认任务 ID，需为 1..128 个不含空白或控制字符的字符。 */
    val jobId: String = "",
    /** 同一任务同时运行（含重试退避）的次数上限，至少为 1。 */
    val maxConcurrency: Int = 1,
    /** 首次失败后允许的额外尝试次数；0 表示不重试。 */
    val maxRetries: Int = 0,
    /** 单次尝试的超时毫秒数；0 表示不设时限。 */
    val timeoutMillis: Long = 0,
    /** 首次重试前的等待毫秒数。 */
    val retryDelayMillis: Long = 0,
    /** 每次重试等待的倍增系数，必须不小于 1.0。 */
    val retryBackoffFactor: Double = 2.0,
    /** 重试等待的毫秒上限；0 表示不额外封顶。 */
    val maxRetryDelayMillis: Long = 0,
    /** 每次重试等待额外叠加的随机毫秒数上限。 */
    val jitterMillis: Long = 0,
)
