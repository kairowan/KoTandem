package io.kotandem.scheduler.job

import io.kotandem.scheduler.trigger.JobTrigger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Project Name: KoTandem
 * Class Name: JobSchedulerLockTest
 * Description: 验证 JobScheduler 与 JobLock 的互斥、跳过报告、重试持锁、取消释放和故障隔离。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class JobSchedulerLockTest {
    private fun TestScope.scheduler(
        lock: JobLock,
        reporter: JobReporter? = null,
        nowMillis: () -> Long = { testScheduler.currentTime },
        leaseMillis: Long = 1_000,
    ): JobScheduler = JobScheduler(
        parent = backgroundScope,
        maxConcurrency = 8,
        reporter = reporter,
        nowMillis = nowMillis,
        jobLock = lock,
        jobLockLeaseMillis = leaseMillis,
    )

    @Test
    fun leaseIsHeldWhileRunningAndReleasedAfterwards() = runTest {
        val lock = InMemoryJobLock()
        val scheduler = scheduler(lock)
        var runs = 0
        var acquireWhileRunning: JobLease? = null
        val handle = scheduler.schedule(
            ScheduledJob(
                id = "exclusive",
                job = { _ ->
                    runs++
                    acquireWhileRunning = lock.acquire("exclusive", testScheduler.currentTime, 1_000)
                },
                trigger = JobTrigger.FixedDelay(delayMillis = 10_000),
            ),
        )
        runCurrent()
        assertEquals(1, runs)
        assertNull(acquireWhileRunning, "scheduler must still hold the lease while the job runs")
        val lease = assertNotNull(lock.acquire("exclusive", testScheduler.currentTime, 1_000))
        assertTrue(lock.release(lease, testScheduler.currentTime))
        handle.cancel()
        scheduler.close()
    }

    @Test
    fun busyLeaseReportsSkippedWithoutRunningUntilReleased() = runTest {
        val lock = InMemoryJobLock()
        val held = assertNotNull(lock.acquire("shared", 0, 5_000))
        val reports = mutableListOf<JobReport>()
        var runs = 0
        val scheduler = scheduler(lock, reporter = { reports += it })
        scheduler.schedule(
            ScheduledJob(
                id = "shared",
                job = { _ -> runs++ },
                trigger = JobTrigger.FixedInterval(initialDelayMillis = 0, intervalMillis = 100),
            ),
        )
        runCurrent()
        assertEquals(0, runs)
        advanceTimeBy(100)
        runCurrent()
        assertEquals(0, runs)
        val skipped = reports.filter { it.outcome == JobOutcome.SKIPPED }
        assertEquals(listOf(1L, 2L), skipped.map { it.runId })
        assertTrue(skipped.all { it.attempt == 0 && !it.willRetry && it.jobId == "shared" })
        assertTrue(reports.all { it.outcome == JobOutcome.SKIPPED })
        assertTrue(lock.release(held, testScheduler.currentTime))
        advanceTimeBy(100)
        runCurrent()
        assertEquals(1, runs)
        assertEquals(JobOutcome.SUCCEEDED, reports.last().outcome)
        scheduler.close()
    }

    @Test
    fun twoSchedulersSharingALockNeverRunTheSameJobConcurrently() = runTest {
        val lock = InMemoryJobLock()
        val reportsB = mutableListOf<JobReport>()
        val runs = mutableListOf<Pair<String, Long>>()
        var active = 0
        var peak = 0
        fun job(instance: String): Job = Job { _ ->
            runs += instance to testScheduler.currentTime
            active++
            peak = maxOf(peak, active)
            try {
                delay(50)
            } finally {
                active--
            }
        }
        val schedulerA = JobScheduler(
            backgroundScope,
            maxConcurrency = 8,
            nowMillis = { testScheduler.currentTime },
            jobLock = lock,
            jobLockLeaseMillis = 5_000,
        )
        val schedulerB = JobScheduler(
            backgroundScope,
            maxConcurrency = 8,
            reporter = { reportsB += it },
            nowMillis = { testScheduler.currentTime },
            jobLock = lock,
            jobLockLeaseMillis = 5_000,
        )
        val handleA = schedulerA.schedule(
            ScheduledJob(id = "shared", job = job("a"), trigger = JobTrigger.FixedInterval(intervalMillis = 100)),
        )
        schedulerB.schedule(
            ScheduledJob(id = "shared", job = job("b"), trigger = JobTrigger.FixedInterval(intervalMillis = 100)),
        )
        runCurrent()
        assertEquals(listOf("a" to 0L), runs)
        assertEquals(1, peak)
        assertTrue(reportsB.any { it.outcome == JobOutcome.SKIPPED })
        advanceTimeBy(50)
        runCurrent()
        assertEquals(0, active)
        handleA.cancel()
        advanceTimeBy(50)
        runCurrent()
        assertEquals(listOf("a" to 0L, "b" to 100L), runs)
        assertEquals(1, peak)
        advanceTimeBy(50)
        runCurrent()
        assertEquals(0, active)
        schedulerA.close()
        schedulerB.close()
    }

    @Test
    fun cancellingAnOccurrenceReleasesItsLease() = runTest {
        val lock = InMemoryJobLock()
        val reports = mutableListOf<JobReport>()
        val scheduler = scheduler(lock, reporter = { reports += it })
        var started = false
        val handle = scheduler.schedule(
            ScheduledJob(
                id = "cancel-lock",
                job = { _ ->
                    started = true
                    delay(100_000)
                },
                trigger = JobTrigger.FixedDelay(delayMillis = 10_000),
            ),
        )
        runCurrent()
        assertTrue(started)
        assertNull(lock.acquire("cancel-lock", testScheduler.currentTime, 1_000))
        handle.cancel()
        runCurrent()
        assertFalse(handle.isActive)
        val lease = assertNotNull(lock.acquire("cancel-lock", testScheduler.currentTime, 1_000))
        assertTrue(lock.release(lease, testScheduler.currentTime))
        assertEquals(listOf(JobOutcome.CANCELLED), reports.map { it.outcome })
        scheduler.close()
    }

    @Test
    fun closingSchedulerReleasesLeasesOfRunningOccurrences() = runTest {
        val lock = InMemoryJobLock()
        val scheduler = scheduler(lock)
        var started = false
        scheduler.schedule(
            ScheduledJob(
                id = "close-lock",
                job = { _ ->
                    started = true
                    delay(100_000)
                },
                trigger = JobTrigger.Cron("0 * * * * *"),
            ),
        )
        runCurrent()
        advanceTimeBy(60_000)
        runCurrent()
        assertTrue(started)
        assertNull(lock.acquire("close-lock", testScheduler.currentTime, 1_000))
        scheduler.close()
        val lease = assertNotNull(lock.acquire("close-lock", testScheduler.currentTime, 1_000))
        assertTrue(lock.release(lease, testScheduler.currentTime))
    }

    @Test
    fun lockAcquireFailureIsReportedAsSkippedAndDoesNotStopTheTriggerLoop() = runTest {
        var acquires = 0
        val lock = object : JobLock {
            override suspend fun acquire(key: String, nowMillis: Long, leaseMillis: Long): JobLease? {
                acquires++
                error("coordinator unavailable")
            }

            override suspend fun renew(lease: JobLease, nowMillis: Long, leaseMillis: Long): JobLease? = null

            override suspend fun release(lease: JobLease, nowMillis: Long): Boolean = false
        }
        val reports = mutableListOf<JobReport>()
        var runs = 0
        val scheduler = scheduler(lock, reporter = { reports += it })
        scheduler.schedule(
            ScheduledJob(
                id = "broken-lock",
                job = { _ -> runs++ },
                trigger = JobTrigger.FixedInterval(initialDelayMillis = 0, intervalMillis = 100),
            ),
        )
        runCurrent()
        advanceTimeBy(200)
        runCurrent()
        assertEquals(0, runs)
        assertEquals(3, acquires)
        assertEquals(3, reports.size)
        assertTrue(reports.all { it.outcome == JobOutcome.SKIPPED && it.attempt == 0 && !it.willRetry })
        scheduler.close()
    }

    @Test
    fun schedulerPassesTheJobIdClockAndLeaseDurationToTheLock() = runTest {
        val requests = mutableListOf<Triple<String, Long, Long>>()
        val releases = mutableListOf<Triple<String, Long, Long>>()
        var sequence = 0L
        val lock = object : JobLock {
            override suspend fun acquire(key: String, nowMillis: Long, leaseMillis: Long): JobLease {
                requests += Triple(key, nowMillis, leaseMillis)
                sequence++
                return JobLease(key, "lease-$sequence", sequence, nowMillis + leaseMillis)
            }

            override suspend fun renew(lease: JobLease, nowMillis: Long, leaseMillis: Long): JobLease? = null

            override suspend fun release(lease: JobLease, nowMillis: Long): Boolean {
                releases += Triple(lease.key, nowMillis, lease.leaseUntilMillis)
                return true
            }
        }
        val reports = mutableListOf<JobReport>()
        val scheduler = JobScheduler(
            parent = backgroundScope,
            maxConcurrency = 8,
            reporter = { reports += it },
            nowMillis = { 5_000L + testScheduler.currentTime },
            jobLock = lock,
            jobLockLeaseMillis = 321,
        )
        scheduler.schedule(
            ScheduledJob(id = "ttl-job", job = { _ -> }, trigger = JobTrigger.FixedDelay(delayMillis = 1_000)),
        )
        runCurrent()
        assertEquals(listOf(Triple("ttl-job", 5_000L, 321L)), requests)
        assertEquals(listOf(Triple("ttl-job", 5_000L, 5_321L)), releases)
        assertEquals(listOf(JobOutcome.SUCCEEDED), reports.map { it.outcome })
        scheduler.close()
    }

    @Test
    fun leaseCoversAllRetriesAndIsReleasedOnce() = runTest {
        var acquires = 0
        var releases = 0
        var sequence = 0L
        val lock = object : JobLock {
            override suspend fun acquire(key: String, nowMillis: Long, leaseMillis: Long): JobLease {
                acquires++
                sequence++
                return JobLease(key, "lease-$sequence", sequence, nowMillis + leaseMillis)
            }

            override suspend fun renew(lease: JobLease, nowMillis: Long, leaseMillis: Long): JobLease? = null

            override suspend fun release(lease: JobLease, nowMillis: Long): Boolean {
                releases++
                return true
            }
        }
        val reports = mutableListOf<JobReport>()
        val scheduler = scheduler(lock, reporter = { reports += it })
        scheduler.schedule(
            ScheduledJob(
                id = "retrying-lock",
                job = { _ -> error("boom") },
                trigger = JobTrigger.FixedDelay(delayMillis = 10_000),
                policy = JobPolicy(maxRetries = 2, retryDelayMillis = 10, retryBackoffFactor = 1.0),
            ),
        )
        runCurrent()
        assertEquals(1, acquires)
        assertEquals(0, releases)
        advanceTimeBy(25)
        runCurrent()
        assertEquals(1, acquires)
        assertEquals(1, releases)
        assertEquals(listOf(1L, 1L, 1L), reports.map { it.runId })
        assertEquals(listOf(true, true, false), reports.map { it.willRetry })
        scheduler.close()
    }
}
