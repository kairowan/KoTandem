package io.kotandem.feature.user.service.usecase

import io.kotandem.scheduler.job.JobOutcome
import io.kotandem.scheduler.job.JobReport
import io.kotandem.scheduler.job.JobReporter
import io.kotandem.scheduler.job.JobScheduler
import io.kotandem.scheduler.job.ScheduledJob
import io.kotandem.scheduler.trigger.JobTrigger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** 可控制失败与耗时尝试的维护服务替身，用来观察生成注册器的调度行为。 */
private class DemoMaintenance : ProfileMaintenance {
    var rebuilds = 0
    var reconciles = 0
    var failedReconciles: Set<Int> = emptySet()
    var reconcileDelayMillis: (Int) -> Long = { 0L }

    override suspend fun rebuildProfileIndex() {
        rebuilds++
    }

    override suspend fun reconcileProfiles() {
        reconciles++
        val attempt = reconciles
        val waitMillis = reconcileDelayMillis(attempt)
        if (waitMillis > 0) delay(waitMillis)
        if (attempt in failedReconciles) error("reconcile unavailable")
    }
}

/**
 * Project Name: KoTandem
 * Class Name: ScheduledProfileMaintenanceTest
 * Description: 用固定 epoch 时钟与虚拟时间验证 @Scheduled 生成注册器的触发、取消、重试、超时和重复 ID。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ScheduledProfileMaintenanceTest {
    private val dayStartMillis = 1_704_067_200_000L

    private fun TestScope.scheduler(startEpochMillis: Long, reporter: JobReporter? = null): JobScheduler =
        JobScheduler(
            parent = backgroundScope,
            maxConcurrency = 4,
            reporter = reporter,
            nowMillis = { startEpochMillis + testScheduler.currentTime },
        )

    @Test
    fun generatedRegistrationFiresEachDeclarationOnceAndStopsAfterCancellation() = runTest {
        val service = DemoMaintenance()
        val scheduler = scheduler(dayStartMillis)
        val handles = ScheduledRegistrations.registerProfileMaintenance(scheduler, service)
        assertEquals(
            listOf(
                "io.kotandem.feature.user.service.usecase.ProfileMaintenance.rebuildProfileIndex",
                "user-profile.reconcile",
            ),
            handles.map { it.jobId },
        )
        runCurrent()
        advanceTimeBy(3 * 60 * 60 * 1000L)
        runCurrent()
        assertEquals(1, service.rebuilds)
        assertEquals(0, service.reconciles)
        advanceTimeBy(500)
        runCurrent()
        assertEquals(1, service.rebuilds)
        advanceTimeBy(60 * 60 * 1000L - 500)
        runCurrent()
        assertEquals(1, service.reconciles)
        handles.forEach { it.cancel() }
        assertFalse(handles.any { it.isActive })
        advanceTimeBy(24 * 60 * 60 * 1000L)
        runCurrent()
        assertEquals(1, service.rebuilds)
        assertEquals(1, service.reconciles)
        scheduler.close()
    }

    @Test
    fun generatedPolicyMapsTimeoutRetryDelayBackoffAndCapIntoTheScheduler() = runTest {
        val service = DemoMaintenance().apply {
            failedReconciles = setOf(1)
            reconcileDelayMillis = { attempt -> if (attempt == 2) 5_000L else 0L }
        }
        val reports = mutableListOf<JobReport>()
        val scheduler = scheduler(dayStartMillis + 4 * 60 * 60 * 1000L - 1_000L, JobReporter { reports += it })
        val handles = ScheduledRegistrations.registerProfileMaintenance(scheduler, service)
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(1, service.reconciles)
        advanceTimeBy(1_499)
        runCurrent()
        assertEquals(1, service.reconciles)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, service.reconciles)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(2, service.reconciles)
        advanceTimeBy(1_999)
        runCurrent()
        assertEquals(2, service.reconciles)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(3, service.reconciles)
        assertEquals(0, service.rebuilds)
        val reconcileReports = reports.filter { it.jobId == "user-profile.reconcile" }
        assertEquals(
            listOf(JobOutcome.FAILED, JobOutcome.TIMED_OUT, JobOutcome.SUCCEEDED),
            reconcileReports.map { it.outcome },
        )
        assertEquals(listOf(1, 2, 3), reconcileReports.map { it.attempt })
        assertEquals(listOf(true, true, false), reconcileReports.map { it.willRetry })
        assertEquals(listOf(1L, 1L, 1L), reconcileReports.map { it.runId })
        handles.forEach { it.cancel() }
        scheduler.close()
    }

    @Test
    fun duplicateJobIdFailsAtRuntimeAndCancelsHandlesScheduledEarlierInTheCall() = runTest {
        val service = DemoMaintenance()
        val scheduler = scheduler(dayStartMillis)
        scheduler.schedule(
            ScheduledJob(
                id = "user-profile.reconcile",
                job = { _ -> },
                trigger = JobTrigger.Cron("0 0 4 * * *"),
            ),
        )
        val failure = assertFailsWith<IllegalArgumentException> {
            ScheduledRegistrations.registerProfileMaintenance(scheduler, service)
        }
        assertTrue("Duplicate job ID" in failure.message.orEmpty())
        advanceTimeBy(3 * 60 * 60 * 1000L)
        runCurrent()
        assertEquals(0, service.rebuilds)
        assertEquals(0, service.reconciles)
        scheduler.close()
    }
}
