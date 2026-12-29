package io.kotandem.data.outbox

import io.kotandem.core.lifecycle.Resource
import io.kotandem.data.transaction.Database
import io.kotandem.data.transaction.SqlSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.math.min
import kotlin.time.Clock

/** 持久化任务队列的消费、租约与重试退避策略。 */
data class JobQueuePolicy(
    val batchSize: Int = 16,
    val maxConcurrency: Int = 4,
    val pollIntervalMillis: Long = 200L,
    val leaseMillis: Long = 30_000L,
    val renewIntervalMillis: Long = 10_000L,
    val maxAttempts: Int = 5,
    val baseRetryDelayMillis: Long = 1_000L,
    val maxRetryDelayMillis: Long = 60_000L,
) {
    init {
        require(batchSize in 1..1_000) { "Invalid job queue batch size" }
        require(maxConcurrency in 1..256) { "Invalid job queue concurrency" }
        require(pollIntervalMillis > 0L) { "Invalid job queue poll interval" }
        require(leaseMillis > 0L && renewIntervalMillis in 1L until leaseMillis) { "Invalid job queue lease settings" }
        require(maxAttempts in 1..100) { "Invalid job queue max attempts" }
        require(baseRetryDelayMillis > 0L && maxRetryDelayMillis >= baseRetryDelayMillis) { "Invalid retry delay" }
    }
}

/** 单条持久化任务执行后的显式结果分类。 */
sealed interface QueuedJobOutcome {
    /**
     * Project Name: KoTandem
     * Class Name: Completed
     * Description: 任务处理成功，确认并移除队列记录。
     */
    data object Completed : QueuedJobOutcome

    /**
     * Project Name: KoTandem
     * Class Name: Retry
     * Description: 任务遇到暂时性故障，按指定延迟或指数退避重排。
     */
    data class Retry(val delayMillis: Long? = null) : QueuedJobOutcome

    /**
     * Project Name: KoTandem
     * Class Name: DeadLetter
     * Description: 任务遇到不可恢复错误，立即移入死信队列等待人工排查。
     */
    data object DeadLetter : QueuedJobOutcome
}

/** 持久化任务队列的运行期只读计数快照，仅含安全数值。 */
data class JobQueueStats(
    val enqueued: Long,
    val completed: Long,
    val retried: Long,
    val deadLettered: Long,
    val requeued: Long,
)

/** 单个业务队列的挂起任务处理器。 */
fun interface JobQueueHandler {
    /** 处理已领取的持久化任务载荷，返回确认、退避重试或死信决策。 */
    suspend fun handle(job: OutboxMessage): QueuedJobOutcome
}

/**
 * 基于 [OutboxStore] 的零中间件持久化异步任务队列。
 *
 * 支持在调用方业务事务 [SqlSession] 中原子入队（业务回滚则任务不会生效），消费端以租约围栏与心跳续期防止
 * 多实例重复执行，失败时按指数退避重排并自动转入死信队列。实现 [Resource]，可接入应用生命周期逆序关闭。
 */
@OptIn(ExperimentalAtomicApi::class)
class OutboxJobQueue(
    private val store: OutboxStore,
    private val database: Database? = null,
    private val policy: JobQueuePolicy = JobQueuePolicy(),
    private val clock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) : Resource {
    private val registryGuard = Mutex()
    private val handlers = mutableMapOf<String, JobQueueHandler>()
    private val lifecycleGuard = Mutex()
    private var workerJob: Job? = null

    private val enqueuedCount = AtomicLong(0L)
    private val completedCount = AtomicLong(0L)
    private val retriedCount = AtomicLong(0L)
    private val deadLetteredCount = AtomicLong(0L)
    private val requeuedCount = AtomicLong(0L)

    /** 注册指定队列名的处理器；重复注册同一队列名会显式拒绝。 */
    suspend fun register(queue: String, handler: JobQueueHandler) {
        require(queue.matches(Regex("[a-zA-Z0-9_.:-]{1,128}"))) { "Invalid queue name" }
        registryGuard.withLock {
            require(queue !in handlers) { "Duplicate job queue handler for $queue" }
            handlers[queue] = handler
        }
    }

    /** 在调用方当前数据库事务内原子入队一条延迟或即时任务；事务提交前消费者不可见。 */
    suspend fun enqueue(
        session: SqlSession,
        jobId: String,
        queue: String,
        payload: String,
        delayMillis: Long = 0L,
    ): OutboxMessage {
        require(delayMillis >= 0L) { "Delay must be non-negative" }
        val availableAt = clock() + delayMillis
        val message = OutboxMessage(
            id = jobId,
            topic = queue,
            payload = payload,
            attempts = 0,
            availableAtMillis = availableAt,
        )
        store.enqueue(session, message)
        enqueuedCount.addAndFetch(1L)
        return message
    }

    /** 使用构造时传入的 [Database] 开启独立事务入队任务。 */
    suspend fun enqueue(
        jobId: String,
        queue: String,
        payload: String,
        delayMillis: Long = 0L,
    ): OutboxMessage {
        val db = requireNotNull(database) { "Database is required for standalone enqueue" }
        return db.transaction {
            enqueue(this, jobId, queue, payload, delayMillis)
        }
    }

    /** 显式将指定死信任务重新投递回就绪队列。 */
    suspend fun requeueDeadLetter(jobId: String): Boolean {
        val ok = store.requeueDeadLetter(jobId, clock())
        if (ok) requeuedCount.addAndFetch(1L)
        return ok
    }

    /** 返回当前实例累计的只读统计计数快照。 */
    fun stats(): JobQueueStats = JobQueueStats(
        enqueued = enqueuedCount.load(),
        completed = completedCount.load(),
        retried = retriedCount.load(),
        deadLettered = deadLetteredCount.load(),
        requeued = requeuedCount.load(),
    )

    /** 拉取并处理一批已到期任务，返回本批领取的任务条数。 */
    suspend fun processOnce(limit: Int = policy.batchSize): Int {
        val now = clock()
        val leases = store.claim(nowMillis = now, leaseUntilMillis = now + policy.leaseMillis, limit = limit)
        if (leases.isEmpty()) return 0
        val semaphore = Semaphore(policy.maxConcurrency)
        kotlinx.coroutines.coroutineScope {
            for (lease in leases) {
                launch {
                    semaphore.withPermit {
                        executeLease(lease)
                    }
                }
            }
        }
        return leases.size
    }

    /** 在指定协程作用域内启动后台轮询消费循环；重复启动会被拒绝。 */
    suspend fun start(scope: CoroutineScope) {
        lifecycleGuard.withLock {
            check(workerJob == null || workerJob?.isActive != true) { "Job queue worker already started" }
            workerJob = scope.launch {
                while (isActive) {
                    val processed = try {
                        processOnce()
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Throwable) {
                        0
                    }
                    if (processed == 0) {
                        delay(policy.pollIntervalMillis)
                    }
                }
            }
        }
    }

    override suspend fun close() {
        val active = lifecycleGuard.withLock {
            val current = workerJob
            workerJob = null
            current
        }
        active?.cancel()
        active?.join()
    }

    private suspend fun executeLease(initialLease: OutboxLease) {
        val handler = registryGuard.withLock { handlers[initialLease.message.topic] }
        if (handler == null) {
            if (store.deadLetter(initialLease, clock())) deadLetteredCount.addAndFetch(1L)
            return
        }
        var currentLease = initialLease
        val leaseLock = Mutex()
        kotlinx.coroutines.coroutineScope {
            val heartbeat = launch {
                while (isActive) {
                    delay(policy.renewIntervalMillis)
                    val refreshed = leaseLock.withLock {
                        val now = clock()
                        store.renew(currentLease, now + policy.leaseMillis, now)?.also { currentLease = it }
                    }
                    if (refreshed == null) break
                }
            }
            val outcome = try {
                handler.handle(initialLease.message)
            } catch (cancel: CancellationException) {
                heartbeat.cancel()
                throw cancel
            } catch (_: Throwable) {
                QueuedJobOutcome.Retry()
            } finally {
                heartbeat.cancel()
            }
            withContext(NonCancellable) {
                val activeLease = leaseLock.withLock { currentLease }
                val now = clock()
                when (outcome) {
                    QueuedJobOutcome.Completed -> {
                        if (store.acknowledge(activeLease, now)) completedCount.addAndFetch(1L)
                    }
                    QueuedJobOutcome.DeadLetter -> {
                        if (store.deadLetter(activeLease, now)) deadLetteredCount.addAndFetch(1L)
                    }
                    is QueuedJobOutcome.Retry -> {
                        val nextAttempt = activeLease.message.attempts + 1
                        if (nextAttempt >= policy.maxAttempts) {
                            if (store.deadLetter(activeLease, now)) deadLetteredCount.addAndFetch(1L)
                        } else {
                            val retryDelay = outcome.delayMillis?.coerceAtLeast(0L) ?: computeBackoff(nextAttempt)
                            val updated = activeLease.message.copy(
                                attempts = nextAttempt,
                                availableAtMillis = now + retryDelay,
                            )
                            if (store.reschedule(activeLease, updated, now)) retriedCount.addAndFetch(1L)
                        }
                    }
                }
            }
        }
    }

    private fun computeBackoff(attempt: Int): Long {
        var delayMillis = policy.baseRetryDelayMillis
        repeat((attempt - 1).coerceAtLeast(0)) {
            if (delayMillis >= policy.maxRetryDelayMillis) return policy.maxRetryDelayMillis
            delayMillis = min(policy.maxRetryDelayMillis, delayMillis * 2L)
        }
        return delayMillis
    }
}
