package io.kotandem.scheduler.job

import io.kotandem.scheduler.trigger.CronExpression
import io.kotandem.scheduler.trigger.JobTrigger
import kotlin.math.pow
import kotlin.random.Random
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Project Name: KoTandem
 * Class Name: JobScheduler
 * Description: 在应用拥有的协程作用域内按触发器运行内存 Job，并统一执行并发、超时、重试、租约互斥与关闭策略。
 *
 * 构造时继承 [parent] 的调度器和父 Job，并创建独立的 SupervisorJob 管理全部触发器与运行；
 * 父作用域取消后调度器拒绝新任务。应用必须调用 [close] 或取消父作用域释放子协程。
 * 调度器不创建线程，也不提供跨重启恢复或任务定义持久化；[jobLock] 默认 null 表示不做协调。
 * [nowMillis] 为 Cron 日历计算与 Job 租约提供 epoch 毫秒时钟，测试应注入与虚拟时间一致的时钟。
 *
 * 提供 [jobLock] 时，每次触发在通过 Job 级并发限制后以 Job ID 为键调用 [JobLock.acquire]，
 * 未取得租约时报告 [JobOutcome.SKIPPED]（attempt 为 0）而不执行。租约在一次触发的全部尝试与退避结束后释放，
 * 取消与关闭时也会释放剩余租约。调度器不会自动续租，[jobLockLeaseMillis] 应覆盖一次触发的最长持续时间；
 * 过期租约的回收与迟到持有者的围栏由 [JobLock] 实现负责。
 */
class JobScheduler(
    parent: CoroutineScope,
    maxConcurrency: Int = 1,
    private val reporter: JobReporter? = null,
    private val random: Random = Random.Default,
    private val nowMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val jobLock: JobLock? = null,
    private val jobLockLeaseMillis: Long = 60_000,
) {
    init {
        require(maxConcurrency >= 1) { "Invalid maxConcurrency" }
        require(jobLockLeaseMillis > 0) { "Invalid jobLockLeaseMillis" }
    }

    private val schedulerJob = SupervisorJob(parent.coroutineContext[Job])
    private val schedulerContext = parent.coroutineContext + schedulerJob + CoroutineName("kotandem-scheduler")
    private val globalPermits = Semaphore(maxConcurrency)
    private val lifecycle = Mutex()
    private val closeLock = Mutex()
    private val jitterLock = Mutex()
    private var closed = false
    private var nextScheduleId = 0L
    private val schedules = mutableListOf<ScheduleState>()

    /**
     * 注册并启动一个 Job，立即返回只控制该项的句柄。
     * 关闭后或父作用域已取消时抛出 IllegalStateException；相同 ID 重复注册（包括句柄取消之后）
     * 抛出 IllegalArgumentException。注册表在整个调度器生命周期内保留 ID，不提供重新注册。
     */
    suspend fun schedule(scheduled: ScheduledJob): JobHandle = lifecycle.withLock {
        check(!closed && schedulerJob.isActive) { "Scheduler is closed" }
        require(schedules.none { it.spec.id == scheduled.id }) { "Duplicate job ID: ${scheduled.id}" }
        val scheduleId = ++nextScheduleId
        val group = SupervisorJob(schedulerJob)
        val runScope = CoroutineScope(schedulerContext + group)
        val state = ScheduleState(scheduleId, scheduled, group, runScope, Semaphore(scheduled.policy.maxConcurrency))
        state.triggerJob = runScope.launch { drive(state) }
        schedules += state
        ScheduleHandle(state)
    }

    /**
     * 停止调度并等待收尾。先拒绝新注册并取消所有触发循环，再处理运行中的尝试：
     * [drainTimeoutMillis] 为 0 时立即取消；大于 0 时最多等待该时长让已开始的运行（含重试退避）自然结束，
     * 超时后取消剩余运行。返回前等待全部子协程结束，包括取消时的 finally。
     * 调用方取消等待时仍会取消并等待子协程，随后传播 CancellationException。
     * 不要在被该调度器运行的 Job 内部调用，否则会等待自身结束；不响应协作取消的任务会阻塞关闭。
     */
    suspend fun close(drainTimeoutMillis: Long = 0) {
        require(drainTimeoutMillis >= 0) { "Invalid drainTimeoutMillis" }
        closeLock.withLock {
            val first = lifecycle.withLock {
                if (closed) {
                    false
                } else {
                    closed = true
                    true
                }
            }
            if (!first) {
                schedulerJob.cancelAndJoin()
                return
            }
            try {
                val triggers = schedules.mapNotNull { it.triggerJob }
                triggers.forEach { it.cancel() }
                triggers.forEach { it.join() }
                if (drainTimeoutMillis > 0) {
                    val running = schedules.flatMap { schedule ->
                        schedule.group.children.filter { it.isActive }.toList()
                    }
                    if (running.isNotEmpty()) withTimeoutOrNull(drainTimeoutMillis) { running.joinAll() }
                }
            } finally {
                withContext(NonCancellable) { schedulerJob.cancelAndJoin() }
            }
        }
    }

    private suspend fun drive(state: ScheduleState) {
        when (val trigger = state.spec.trigger) {
            is JobTrigger.FixedDelay -> {
                delay(trigger.initialDelayMillis)
                while (true) {
                    val runId = ++state.nextRunId
                    startOccurrence(state, runId)?.join()
                    delay(addMillis(trigger.delayMillis, nextJitter(state.spec.policy.jitterMillis)))
                }
            }
            is JobTrigger.FixedInterval -> {
                delay(trigger.initialDelayMillis)
                while (true) {
                    val runId = ++state.nextRunId
                    startOccurrence(state, runId)
                    delay(addMillis(trigger.intervalMillis, nextJitter(state.spec.policy.jitterMillis)))
                }
            }
            is JobTrigger.Cron -> driveCron(state, trigger)
        }
    }

    /**
     * 按 Cron 的下一次日历时刻挂起等待，每次只触发一次。
     *
     * 若延迟结束时当前时钟已经越过至少一个后续触发点，说明本次及更早的时刻都已过期：
     * 不补跑，改用 [CronExpression.nextAfter] 取当前时钟之后的下一次。时钟未前进时（如测试的
     * 虚拟时钟）仍以计划时刻为基准推进，避免同一时刻重复触发。
     */
    private suspend fun driveCron(state: ScheduleState, trigger: JobTrigger.Cron) {
        val schedule = CronExpression.parse(trigger.expression, trigger.utcOffsetMinutes)
        var next = schedule.nextAfter(nowMillis()) ?: return
        while (true) {
            val waitMillis = next - nowMillis()
            if (waitMillis > 0) delay(waitMillis)
            val now = nowMillis()
            if (now >= next) {
                val following = schedule.nextAfter(next)
                if (following != null && following <= now) {
                    next = schedule.nextAfter(now) ?: return
                    continue
                }
            }
            val runId = ++state.nextRunId
            startOccurrence(state, runId)
            next = schedule.nextAfter(maxOf(next, now)) ?: return
        }
    }

    /** 取得 Job 级许可后异步启动一次触发；已满时报告 SKIPPED 并返回 null。 */
    private fun startOccurrence(state: ScheduleState, runId: Long): Job? {
        if (!state.perJob.tryAcquire()) {
            publish(state, runId, attempt = 0, outcome = JobOutcome.SKIPPED, willRetry = false)
            return null
        }
        return try {
            state.runScope.launch {
                try {
                    executeOccurrence(state, runId)
                } finally {
                    state.perJob.release()
                }
            }
        } catch (error: Throwable) {
            state.perJob.release()
            throw error
        }
    }

    /**
     * 可选地在一次触发的全部尝试之前取得 Job 互斥租约，结束后释放。
     * 租约获取失败（返回 null 或非取消异常）按 SKIPPED 报告且不执行任务；取消时仍释放已取得的租约。
     */
    private suspend fun executeOccurrence(state: ScheduleState, runId: Long) {
        val lock = jobLock
        if (lock == null) {
            executeAttempts(state, runId)
            return
        }
        val lease = try {
            lock.acquire(state.spec.id, nowMillis(), jobLockLeaseMillis)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Throwable) {
            null
        }
        if (lease == null) {
            publish(state, runId, attempt = 0, outcome = JobOutcome.SKIPPED, willRetry = false)
            return
        }
        try {
            executeAttempts(state, runId)
        } finally {
            withContext(NonCancellable) {
                try {
                    lock.release(lease, nowMillis())
                } catch (_: Throwable) {
                    // 释放失败不能覆盖本次运行结果；租约到期后由锁实现回收，迟到释放应被版本围栏拒绝。
                }
            }
        }
    }

    /** 在 Job 级许可内执行一次触发（含重试）；重试共享 runId，每次尝试单独获取全局并发许可。 */
    private suspend fun executeAttempts(state: ScheduleState, runId: Long) {
        val spec = state.spec
        val policy = spec.policy
        var attempt = 1
        while (true) {
            val context = JobContext(spec.id, state.scheduleId, runId, attempt)
            val outcome = try {
                attemptOutcome(state, context)
            } catch (cancel: CancellationException) {
                publish(state, runId, attempt, JobOutcome.CANCELLED, willRetry = false)
                throw cancel
            }
            if (outcome == JobOutcome.SUCCEEDED) {
                publish(state, runId, attempt, outcome, willRetry = false)
                return
            }
            val retry = attempt <= policy.maxRetries
            publish(state, runId, attempt, outcome, willRetry = retry)
            if (!retry) return
            delay(retryDelayMillis(policy, attempt))
            attempt++
        }
    }

    /** 等待全局许可后执行一次尝试；许可只覆盖单次尝试，重试退避期间释放给其他 Job。 */
    private suspend fun attemptOutcome(state: ScheduleState, context: JobContext): JobOutcome =
        globalPermits.withPermit {
            val job = state.spec.job
            val timeoutMillis = state.spec.policy.timeoutMillis
            if (timeoutMillis == null) {
                try {
                    job.execute(context)
                    JobOutcome.SUCCEEDED
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Throwable) {
                    JobOutcome.FAILED
                }
            } else {
                try {
                    withTimeout(timeoutMillis) { job.execute(context) }
                    JobOutcome.SUCCEEDED
                } catch (_: TimeoutCancellationException) {
                    // 配置时限后，Job 内部未捕获的同类型超时也按 TIMED_OUT 归类，不再区分来源。
                    JobOutcome.TIMED_OUT
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Throwable) {
                    JobOutcome.FAILED
                }
            }
        }

    private suspend fun retryDelayMillis(policy: JobPolicy, failedAttempt: Int): Long {
        val scaled = policy.retryDelayMillis.toDouble() * policy.retryBackoffFactor.pow(failedAttempt - 1)
        val capped = policy.maxRetryDelayMillis?.let { minOf(scaled, it.toDouble()) } ?: scaled
        val base = capped.coerceIn(0.0, Long.MAX_VALUE.toDouble()).toLong()
        return addMillis(base, nextJitter(policy.jitterMillis))
    }

    private suspend fun nextJitter(maxInclusive: Long): Long {
        if (maxInclusive <= 0) return 0
        return jitterLock.withLock {
            if (maxInclusive == Long.MAX_VALUE) random.nextLong() and Long.MAX_VALUE
            else random.nextLong(0, maxInclusive + 1)
        }
    }

    private fun publish(
        state: ScheduleState,
        runId: Long,
        attempt: Int,
        outcome: JobOutcome,
        willRetry: Boolean,
    ) {
        val observer = reporter ?: return
        val report = JobReport(state.spec.id, state.scheduleId, runId, attempt, outcome, willRetry)
        try {
            observer.report(report)
        } catch (_: Throwable) {
            // 报告钩子的失败必须与调度隔离；报告只含稳定标识，不承载原始异常。
        }
    }

    private companion object {
        fun addMillis(first: Long, second: Long): Long =
            if (second > Long.MAX_VALUE - first) Long.MAX_VALUE else first + second
    }
}

/** 单个注册项的内存状态；nextRunId 只由其唯一的触发循环推进，triggerJob 在注册锁内赋值。 */
private class ScheduleState(
    val scheduleId: Long,
    val spec: ScheduledJob,
    val group: Job,
    val runScope: CoroutineScope,
    val perJob: Semaphore,
) {
    var triggerJob: Job? = null
    var nextRunId: Long = 0
}

/** 绑定到单个注册项的句柄，取消只影响该注册项。 */
private class ScheduleHandle(private val state: ScheduleState) : JobHandle {
    override val jobId: String get() = state.spec.id
    override val scheduleId: Long get() = state.scheduleId
    override val isActive: Boolean get() = state.group.isActive
    override fun cancel() {
        state.group.cancel(CancellationException("Scheduled job cancelled"))
    }
}
