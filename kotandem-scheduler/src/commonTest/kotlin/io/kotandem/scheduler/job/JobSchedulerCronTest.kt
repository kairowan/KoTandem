package io.kotandem.scheduler.job

import io.kotandem.scheduler.trigger.JobTrigger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Project Name: KoTandem
 * Class Name: JobSchedulerCronTest
 * Description: 用虚拟时间与注入的 epoch 时钟验证 Cron 调度，包括时区、过期跳过、并发跳过和取消。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class JobSchedulerCronTest {
    private val baseEpochMillis = 1_704_067_200_000L

    private fun TestScope.cronScheduler(
        nowMillis: () -> Long = { baseEpochMillis + testScheduler.currentTime },
        reporter: JobReporter? = null,
        maxConcurrency: Int = 8,
    ): JobScheduler = JobScheduler(backgroundScope, maxConcurrency, reporter, nowMillis = nowMillis)

    @Test
    fun cronFiresAtNextCalendarTimeAndDoesNotRepeatSameOccurrence() = runTest {
        val starts = mutableListOf<Pair<Long, Long>>()
        val scheduler = cronScheduler()
        scheduler.schedule(
            ScheduledJob(
                id = "daily",
                job = { context -> starts += testScheduler.currentTime to context.runId },
                trigger = JobTrigger.Cron("0 0 3 * * *"),
            ),
        )
        runCurrent()
        advanceTimeBy(3 * 60 * 60 * 1000L - 1)
        runCurrent()
        assertTrue(starts.isEmpty())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(3 * 60 * 60 * 1000L to 1L), starts)
        advanceTimeBy(24 * 60 * 60 * 1000L)
        runCurrent()
        assertEquals(listOf(3 * 60 * 60 * 1000L to 1L, 27 * 60 * 60 * 1000L to 2L), starts)
        advanceTimeBy(500)
        runCurrent()
        assertEquals(2, starts.size)
        scheduler.close()
    }

    @Test
    fun cronScheduledExactlyAtAMatchingSecondWaitsForTheNextMatch() = runTest {
        val matchingSecond = 1_704_078_000_000L // 2024-01-01T03:00:00Z
        val starts = mutableListOf<Long>()
        val scheduler = cronScheduler(nowMillis = { matchingSecond + testScheduler.currentTime })
        scheduler.schedule(
            ScheduledJob(
                id = "exact-boundary",
                job = { _ -> starts += testScheduler.currentTime },
                trigger = JobTrigger.Cron("0 0 3 * * *"),
            ),
        )
        runCurrent()
        advanceTimeBy(24 * 60 * 60 * 1000L - 1)
        runCurrent()
        assertTrue(starts.isEmpty())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(24 * 60 * 60 * 1000L), starts)
        scheduler.close()
    }

    @Test
    fun fiveFieldCronUsesFixedOffsetAndSecondZero() = runTest {
        val starts = mutableListOf<Long>()
        val scheduler = cronScheduler()
        scheduler.schedule(
            ScheduledJob(
                id = "shifted",
                job = { _ -> starts += baseEpochMillis + testScheduler.currentTime },
                trigger = JobTrigger.Cron("0 3 * * *", utcOffsetMinutes = 480),
            ),
        )
        runCurrent()
        advanceTimeBy(19 * 60 * 60 * 1000L)
        runCurrent()
        assertEquals(listOf(1_704_135_600_000L), starts)
        assertEquals(0L, starts.single() % 60_000L)
        advanceTimeBy(24 * 60 * 60 * 1000L)
        runCurrent()
        assertEquals(listOf(1_704_135_600_000L, 1_704_222_000_000L), starts)
        scheduler.close()
    }

    @Test
    fun cronSkipsExpiredOccurrencesWhenTheInjectedClockJumps() = runTest {
        var now = baseEpochMillis
        val starts = mutableListOf<Triple<Long, Long, Long>>()
        val scheduler = cronScheduler(nowMillis = { now })
        scheduler.schedule(
            ScheduledJob(
                id = "every-minute",
                job = { context ->
                    starts += Triple(testScheduler.currentTime, now, context.runId)
                },
                trigger = JobTrigger.Cron("0 * * * * *"),
            ),
        )
        runCurrent()
        advanceTimeBy(30_000)
        runCurrent()
        assertTrue(starts.isEmpty())

        now = baseEpochMillis + 5 * 60_000L + 30_000L
        advanceTimeBy(30_000)
        runCurrent()
        assertTrue(starts.isEmpty(), "00:01 through 00:05 were already past and must be skipped")

        now = baseEpochMillis + 6 * 60_000L
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals(1, starts.size)
        assertEquals(90_000L, starts.single().first)
        assertEquals(baseEpochMillis + 6 * 60_000L, starts.single().second)
        assertEquals(1L, starts.single().third)

        now = baseEpochMillis + 7 * 60_000L
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(listOf(90_000L, 150_000L), starts.map { it.first })
        assertEquals(listOf(1L, 2L), starts.map { it.third })
        scheduler.close()
    }

    @Test
    fun cronSkipsOverlappingTicksAtThePerJobConcurrencyLimit() = runTest {
        val starts = mutableListOf<Long>()
        val reports = mutableListOf<JobReport>()
        val scheduler = cronScheduler(reporter = { reports += it })
        scheduler.schedule(
            ScheduledJob(
                id = "overlap",
                job = { _ ->
                    starts += testScheduler.currentTime
                    delay(2_500)
                },
                trigger = JobTrigger.Cron("* * * * * *"),
                policy = JobPolicy(maxConcurrency = 1),
            ),
        )
        runCurrent()
        advanceTimeBy(4_000)
        runCurrent()
        assertEquals(listOf(1_000L, 4_000L), starts)
        val skipped = reports.filter { it.outcome == JobOutcome.SKIPPED }
        assertEquals(listOf(2L, 3L), skipped.map { it.runId })
        assertTrue(skipped.all { it.attempt == 0 && !it.willRetry && it.jobId == "overlap" })
        assertTrue(reports.any { it.outcome == JobOutcome.SUCCEEDED && it.runId == 1L })
        scheduler.close()
    }

    @Test
    fun cancellingCronHandleStopsFutureOccurrences() = runTest {
        val starts = mutableListOf<Long>()
        val scheduler = cronScheduler()
        val handle = scheduler.schedule(
            ScheduledJob(
                id = "cancelled-cron",
                job = { _ -> starts += testScheduler.currentTime },
                trigger = JobTrigger.Cron("0 * * * * *"),
            ),
        )
        runCurrent()
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(listOf(60_000L), starts)
        assertTrue(handle.isActive)
        handle.cancel()
        assertFalse(handle.isActive)
        advanceTimeBy(300_000)
        runCurrent()
        assertEquals(listOf(60_000L), starts)
        scheduler.close()
    }
}
