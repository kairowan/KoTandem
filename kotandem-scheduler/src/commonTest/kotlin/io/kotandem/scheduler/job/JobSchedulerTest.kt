package io.kotandem.scheduler.job

import io.kotandem.scheduler.trigger.JobTrigger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Project Name: KoTandem
 * Class Name: JobSchedulerTest
 * Description: 用虚拟时间验证调度器触发、并发、重试、超时、取消、关闭与失败隔离语义。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class JobSchedulerTest {
    private fun TestScope.newScheduler(
        maxConcurrency: Int = 8,
        reporter: JobReporter? = null,
        random: Random = Random(0),
    ): JobScheduler = JobScheduler(backgroundScope, maxConcurrency, reporter, random)

    @Test
    fun fixedDelayWaitsForCompletionAndHonorsInitialDelay() = runTest {
        val started = mutableListOf<Long>()
        var running = 0
        var peak = 0
        val scheduler = newScheduler(maxConcurrency = 4)
        scheduler.schedule(
            ScheduledJob(
                id = "delayed",
                job = { _ ->
                    started += testScheduler.currentTime
                    running++
                    peak = maxOf(peak, running)
                    delay(30)
                    running--
                },
                trigger = JobTrigger.FixedDelay(initialDelayMillis = 100, delayMillis = 50),
            ),
        )
        advanceTimeBy(320)
        runCurrent()
        assertEquals(listOf(100L, 180L, 260L), started)
        assertEquals(1, peak)
        scheduler.close()
    }

    @Test
    fun fixedIntervalHonorsInitialDelay() = runTest {
        val started = mutableListOf<Long>()
        val scheduler = newScheduler()
        scheduler.schedule(
            ScheduledJob(
                id = "interval-start",
                job = { _ -> started += testScheduler.currentTime },
                trigger = JobTrigger.FixedInterval(initialDelayMillis = 50, intervalMillis = 100),
            ),
        )
        advanceTimeBy(260)
        runCurrent()
        assertEquals(listOf(50L, 150L, 250L), started)
        scheduler.close()
    }

    @Test
    fun fixedIntervalSkipsTicksWhilePreviousRunIsActive() = runTest {
        val started = mutableListOf<Long>()
        val reports = mutableListOf<JobReport>()
        val scheduler = newScheduler(reporter = { reports += it })
        scheduler.schedule(
            ScheduledJob(
                id = "interval",
                job = { _ ->
                    started += testScheduler.currentTime
                    delay(150)
                },
                trigger = JobTrigger.FixedInterval(initialDelayMillis = 0, intervalMillis = 100),
            ),
        )
        advanceTimeBy(450)
        runCurrent()
        assertEquals(listOf(0L, 200L, 400L), started)
        val skipped = reports.filter { it.outcome == JobOutcome.SKIPPED }
        assertEquals(listOf(2L, 4L), skipped.map { it.runId })
        assertTrue(skipped.all { it.attempt == 0 && !it.willRetry && it.jobId == "interval" && it.scheduleId == 1L })
        scheduler.close()
    }

    @Test
    fun globalConcurrencyCapQueuesRunsAcrossJobs() = runTest {
        val started = mutableListOf<Pair<String, Long>>()
        var active = 0
        var peak = 0
        val scheduler = newScheduler(maxConcurrency = 1)
        for (id in listOf("a", "b")) {
            scheduler.schedule(
                ScheduledJob(
                    id = id,
                    job = { _ ->
                        started += id to testScheduler.currentTime
                        active++
                        peak = maxOf(peak, active)
                        delay(80)
                        active--
                    },
                    trigger = JobTrigger.FixedDelay(delayMillis = 1_000),
                ),
            )
        }
        advanceTimeBy(170)
        runCurrent()
        assertEquals(1, peak)
        assertEquals(listOf("a" to 0L, "b" to 80L), started)
        scheduler.close()
    }

    @Test
    fun perJobConcurrencyCapAllowsBoundedOverlap() = runTest {
        var active = 0
        var peak = 0
        val scheduler = newScheduler(maxConcurrency = 4)
        scheduler.schedule(
            ScheduledJob(
                id = "overlap",
                job = { _ ->
                    active++
                    peak = maxOf(peak, active)
                    delay(50)
                    active--
                },
                trigger = JobTrigger.FixedInterval(initialDelayMillis = 0, intervalMillis = 10),
                policy = JobPolicy(maxConcurrency = 2),
            ),
        )
        advanceTimeBy(35)
        runCurrent()
        assertEquals(2, peak)
        scheduler.close()
    }

    @Test
    fun retriesUseExponentialBackoffAndShareTheRunId() = runTest {
        val attempts = mutableListOf<Pair<Int, Long>>()
        val contexts = mutableListOf<JobContext>()
        val reports = mutableListOf<JobReport>()
        val scheduler = newScheduler(maxConcurrency = 1, reporter = { reports += it })
        scheduler.schedule(
            ScheduledJob(
                id = "retry",
                job = { context ->
                    contexts += context
                    attempts += context.attempt to testScheduler.currentTime
                    if (context.attempt < 3) error("private failure text")
                },
                trigger = JobTrigger.FixedDelay(delayMillis = 1_000),
                policy = JobPolicy(maxRetries = 2, retryDelayMillis = 100, retryBackoffFactor = 2.0),
            ),
        )
        advanceTimeBy(300)
        runCurrent()
        assertEquals(listOf(1 to 0L, 2 to 100L, 3 to 300L), attempts)
        assertEquals(setOf(1L), contexts.map { it.runId }.toSet())
        assertEquals(1L, contexts.first().scheduleId)
        assertEquals("retry", contexts.first().jobId)
        assertEquals(listOf(JobOutcome.FAILED, JobOutcome.FAILED, JobOutcome.SUCCEEDED), reports.map { it.outcome })
        assertEquals(listOf(true, true, false), reports.map { it.willRetry })
        scheduler.close()
    }

    @Test
    fun exhaustedRetriesStopUntilTheNextTrigger() = runTest {
        val attempts = mutableListOf<Pair<Int, Long>>()
        val reports = mutableListOf<JobReport>()
        val scheduler = newScheduler(reporter = { reports += it })
        scheduler.schedule(
            ScheduledJob(
                id = "exhausted",
                job = { context ->
                    attempts += context.attempt to testScheduler.currentTime
                    error("private failure text")
                },
                trigger = JobTrigger.FixedDelay(delayMillis = 500),
                policy = JobPolicy(maxRetries = 1, retryDelayMillis = 20),
            ),
        )
        advanceTimeBy(600)
        runCurrent()
        assertEquals(listOf(1 to 0L, 2 to 20L, 1 to 520L, 2 to 540L), attempts)
        assertEquals(listOf(1L, 1L, 2L, 2L), reports.map { it.runId })
        assertEquals(listOf(true, false, true, false), reports.map { it.willRetry })
        assertTrue(reports.all { it.outcome == JobOutcome.FAILED })
        scheduler.close()
    }

    @Test
    fun timeoutCancelsTheAttemptAndCanRetryToSuccess() = runTest {
        val attempts = mutableListOf<Pair<Int, Long>>()
        val reports = mutableListOf<JobReport>()
        var cancellationObserved = 0
        val scheduler = newScheduler(reporter = { reports += it })
        scheduler.schedule(
            ScheduledJob(
                id = "timeout",
                job = { context ->
                    attempts += context.attempt to testScheduler.currentTime
                    if (context.attempt == 1) {
                        try {
                            delay(1_000)
                        } finally {
                            cancellationObserved++
                        }
                    }
                },
                trigger = JobTrigger.FixedDelay(delayMillis = 1_000),
                policy = JobPolicy(timeoutMillis = 50, maxRetries = 1, retryDelayMillis = 10),
            ),
        )
        advanceTimeBy(70)
        runCurrent()
        assertEquals(listOf(1 to 0L, 2 to 60L), attempts)
        assertEquals(1, cancellationObserved)
        assertEquals(listOf(JobOutcome.TIMED_OUT, JobOutcome.SUCCEEDED), reports.map { it.outcome })
        assertEquals(listOf(true, false), reports.map { it.willRetry })
        scheduler.close()
    }

    @Test
    fun timeoutIsFinalWithoutRetryAndDoesNotBlockOtherJobs() = runTest {
        val reports = mutableListOf<JobReport>()
        var fastRuns = 0
        val scheduler = newScheduler(maxConcurrency = 1, reporter = { reports += it })
        scheduler.schedule(
            ScheduledJob(
                id = "slow",
                job = { _ -> delay(1_000) },
                trigger = JobTrigger.FixedDelay(delayMillis = 1_000),
                policy = JobPolicy(timeoutMillis = 25),
            ),
        )
        scheduler.schedule(
            ScheduledJob(
                id = "fast",
                job = { _ -> fastRuns++ },
                trigger = JobTrigger.FixedDelay(delayMillis = 10),
            ),
        )
        advanceTimeBy(30)
        runCurrent()
        val slow = reports.filter { it.jobId == "slow" }
        assertEquals(listOf(JobOutcome.TIMED_OUT), slow.map { it.outcome })
        assertFalse(slow.single().willRetry)
        assertTrue(fastRuns >= 1)
        scheduler.close()
    }

    @Test
    fun closeCancelsRunningAttemptsAndRejectsNewRegistrations() = runTest {
        val reports = mutableListOf<JobReport>()
        var started = false
        var finished = false
        val scheduler = newScheduler(reporter = { reports += it })
        val handle = scheduler.schedule(
            ScheduledJob(
                id = "closing",
                job = { _ ->
                    started = true
                    delay(1_000)
                    finished = true
                },
                trigger = JobTrigger.FixedDelay(delayMillis = 500),
            ),
        )
        advanceTimeBy(100)
        assertTrue(started)
        assertTrue(handle.isActive)
        scheduler.close()
        assertFalse(handle.isActive)
        assertFalse(finished)
        assertEquals(listOf(JobOutcome.CANCELLED), reports.map { it.outcome })
        assertFailsWith<IllegalStateException> {
            scheduler.schedule(
                ScheduledJob(id = "late", job = { _ -> }, trigger = JobTrigger.FixedDelay(delayMillis = 10)),
            )
        }
        scheduler.close()
        val count = reports.size
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(count, reports.size)
    }

    @Test
    fun closeDrainAllowsRunningAttemptToFinish() = runTest {
        var completed = 0
        var cancelled = 0
        val scheduler = newScheduler()
        scheduler.schedule(
            ScheduledJob(
                id = "drained",
                job = { _ ->
                    try {
                        delay(200)
                        completed++
                    } catch (cancel: CancellationException) {
                        cancelled++
                        throw cancel
                    }
                },
                trigger = JobTrigger.FixedDelay(delayMillis = 1_000),
            ),
        )
        advanceTimeBy(50)
        scheduler.close(drainTimeoutMillis = 500)
        assertEquals(200L, testScheduler.currentTime)
        assertEquals(1, completed)
        assertEquals(0, cancelled)
    }

    @Test
    fun closeDrainCancelsAttemptsThatOutliveTheDeadline() = runTest {
        var completed = 0
        var cancelled = 0
        val scheduler = newScheduler()
        scheduler.schedule(
            ScheduledJob(
                id = "lingering",
                job = { _ ->
                    try {
                        delay(1_000)
                        completed++
                    } catch (cancel: CancellationException) {
                        cancelled++
                        throw cancel
                    }
                },
                trigger = JobTrigger.FixedDelay(delayMillis = 1_000),
            ),
        )
        advanceTimeBy(50)
        scheduler.close(drainTimeoutMillis = 500)
        assertEquals(550L, testScheduler.currentTime)
        assertEquals(0, completed)
        assertEquals(1, cancelled)
    }

    @Test
    fun duplicateIdsAreRejectedEvenAfterHandleCancellation() = runTest {
        val scheduler = newScheduler()
        val first = scheduler.schedule(
            ScheduledJob(id = "same", job = { _ -> }, trigger = JobTrigger.FixedDelay(delayMillis = 10)),
        )
        assertEquals(1L, first.scheduleId)
        assertFailsWith<IllegalArgumentException> {
            scheduler.schedule(
                ScheduledJob(id = "same", job = { _ -> }, trigger = JobTrigger.FixedDelay(delayMillis = 10)),
            )
        }
        first.cancel()
        assertFailsWith<IllegalArgumentException> {
            scheduler.schedule(
                ScheduledJob(id = "same", job = { _ -> }, trigger = JobTrigger.FixedDelay(delayMillis = 10)),
            )
        }
        val other = scheduler.schedule(
            ScheduledJob(id = "other", job = { _ -> }, trigger = JobTrigger.FixedDelay(delayMillis = 10)),
        )
        assertEquals(2L, other.scheduleId)
        scheduler.close()
    }

    @Test
    fun cancellingAHandleStopsOnlyThatJob() = runTest {
        var firstRuns = 0
        var secondRuns = 0
        val scheduler = newScheduler()
        val first = scheduler.schedule(
            ScheduledJob(
                id = "first",
                job = { _ -> firstRuns++ },
                trigger = JobTrigger.FixedInterval(intervalMillis = 10),
            ),
        )
        scheduler.schedule(
            ScheduledJob(
                id = "second",
                job = { _ -> secondRuns++ },
                trigger = JobTrigger.FixedInterval(intervalMillis = 10),
            ),
        )
        advanceTimeBy(25)
        runCurrent()
        val firstBefore = firstRuns
        assertTrue(firstBefore >= 1)
        assertTrue(first.isActive)
        first.cancel()
        assertFalse(first.isActive)
        advanceTimeBy(30)
        runCurrent()
        assertEquals(firstBefore, firstRuns)
        assertTrue(secondRuns > firstBefore)
        scheduler.close()
    }

    @Test
    fun cancellingDuringRetryBackoffStopsFurtherAttempts() = runTest {
        var attempts = 0
        val scheduler = newScheduler()
        val handle = scheduler.schedule(
            ScheduledJob(
                id = "backoff-cancel",
                job = { _ ->
                    attempts++
                    error("fail")
                },
                trigger = JobTrigger.FixedDelay(delayMillis = 10_000),
                policy = JobPolicy(maxRetries = 3, retryDelayMillis = 100),
            ),
        )
        advanceTimeBy(150)
        assertEquals(2, attempts)
        handle.cancel()
        assertFalse(handle.isActive)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(2, attempts)
        scheduler.close()
    }

    @Test
    fun failuresAndBrokenReportersDoNotStopOtherJobs() = runTest {
        val reports = mutableListOf<JobReport>()
        var healthy = 0
        val scheduler = newScheduler(reporter = { report ->
            reports += report
            error("reporter failure")
        })
        scheduler.schedule(
            ScheduledJob(
                id = "failing",
                job = { _ -> error("private payload") },
                trigger = JobTrigger.FixedInterval(intervalMillis = 10),
            ),
        )
        scheduler.schedule(
            ScheduledJob(
                id = "healthy",
                job = { _ -> healthy++ },
                trigger = JobTrigger.FixedInterval(intervalMillis = 10),
            ),
        )
        advanceTimeBy(35)
        runCurrent()
        assertTrue(healthy >= 3)
        assertTrue(reports.any { it.jobId == "failing" && it.outcome == JobOutcome.FAILED })
        assertTrue(reports.any { it.jobId == "healthy" && it.outcome == JobOutcome.SUCCEEDED })
        assertFalse(reports.toString().contains("private"))
        assertFalse(reports.toString().contains("reporter failure"))
        scheduler.close()
    }

    @Test
    fun scheduleJitterStaysWithinBoundsAndLeavesInitialDelayAlone() = runTest {
        val started = mutableListOf<Long>()
        val scheduler = newScheduler(maxConcurrency = 1, random = Random(7))
        scheduler.schedule(
            ScheduledJob(
                id = "jitter-schedule",
                job = { _ -> started += testScheduler.currentTime },
                trigger = JobTrigger.FixedDelay(initialDelayMillis = 0, delayMillis = 100),
                policy = JobPolicy(jitterMillis = 20),
            ),
        )
        advanceTimeBy(1_050)
        runCurrent()
        assertEquals(0L, started.first())
        assertTrue(started.size >= 5)
        val gaps = started.zipWithNext { first, second -> second - first }
        assertTrue(gaps.all { it in 100..120 })
        assertTrue(gaps.any { it > 100 })
        scheduler.close()
    }

    @Test
    fun retryJitterStaysWithinBounds() = runTest {
        val attempts = mutableListOf<Long>()
        val scheduler = newScheduler(random = Random(3))
        scheduler.schedule(
            ScheduledJob(
                id = "jitter-retry",
                job = { context ->
                    attempts += testScheduler.currentTime
                    if (context.attempt <= 4) error("fail")
                },
                trigger = JobTrigger.FixedDelay(delayMillis = 10_000),
                policy = JobPolicy(
                    maxRetries = 4,
                    retryDelayMillis = 50,
                    retryBackoffFactor = 1.0,
                    jitterMillis = 10,
                ),
            ),
        )
        advanceTimeBy(400)
        runCurrent()
        assertEquals(5, attempts.size)
        val gaps = attempts.zipWithNext { first, second -> second - first }
        assertTrue(gaps.all { it in 50..60 })
        scheduler.close()
    }

    @Test
    fun cancelledParentScopeStopsRunsAndRejectsRegistrations() = runTest {
        val reports = mutableListOf<JobReport>()
        val parentJob = Job(backgroundScope.coroutineContext[Job])
        val parent = CoroutineScope(backgroundScope.coroutineContext + parentJob)
        val scheduler = JobScheduler(parent, reporter = { reports += it })
        scheduler.schedule(
            ScheduledJob(
                id = "child",
                job = { _ -> delay(1_000) },
                trigger = JobTrigger.FixedDelay(delayMillis = 1_000),
            ),
        )
        advanceTimeBy(100)
        parentJob.cancel()
        advanceTimeBy(1)
        runCurrent()
        assertTrue(reports.any { it.outcome == JobOutcome.CANCELLED })
        assertFailsWith<IllegalStateException> {
            scheduler.schedule(
                ScheduledJob(id = "rejected", job = { _ -> }, trigger = JobTrigger.FixedDelay(delayMillis = 10)),
            )
        }
        scheduler.close()
    }

    @Test
    fun invalidConfigurationIsRejected() = runTest {
        assertFailsWith<IllegalArgumentException> { JobPolicy(timeoutMillis = 0) }
        assertFailsWith<IllegalArgumentException> { JobPolicy(maxConcurrency = 0) }
        assertFailsWith<IllegalArgumentException> { JobPolicy(maxRetries = -1) }
        assertFailsWith<IllegalArgumentException> { JobPolicy(retryDelayMillis = -1) }
        assertFailsWith<IllegalArgumentException> { JobPolicy(retryBackoffFactor = 0.5) }
        assertFailsWith<IllegalArgumentException> { JobPolicy(retryBackoffFactor = Double.NaN) }
        assertFailsWith<IllegalArgumentException> { JobPolicy(maxRetryDelayMillis = 0) }
        assertFailsWith<IllegalArgumentException> { JobPolicy(jitterMillis = -1) }
        assertFailsWith<IllegalArgumentException> { JobTrigger.FixedDelay(initialDelayMillis = -1, delayMillis = 10) }
        assertFailsWith<IllegalArgumentException> { JobTrigger.FixedDelay(delayMillis = 0) }
        assertFailsWith<IllegalArgumentException> { JobTrigger.FixedInterval(intervalMillis = 0) }
        assertFailsWith<IllegalArgumentException> {
            ScheduledJob(id = "has space", job = { _ -> }, trigger = JobTrigger.FixedDelay(delayMillis = 10))
        }
        assertFailsWith<IllegalArgumentException> {
            ScheduledJob(id = "", job = { _ -> }, trigger = JobTrigger.FixedDelay(delayMillis = 10))
        }
    }
}
