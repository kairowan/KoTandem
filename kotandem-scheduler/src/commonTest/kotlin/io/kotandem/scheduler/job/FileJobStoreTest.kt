package io.kotandem.scheduler.job

import io.kotandem.scheduler.trigger.JobTrigger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okio.FileSystem
import okio.buffer

/**
 * Project Name: KoTandem
 * Class Name: FileJobStoreTest
 * Description: 验证文件 JobStore 的持久化往返、覆盖、删除与损坏文件拒绝。
 */
class FileJobStoreTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun restoreRebindsAndSchedulesStoredDefinitions() = runTest {
        val store = InMemoryJobStore()
        store.put(JobDefinition("due", JobTrigger.FixedDelay(initialDelayMillis = 10, delayMillis = 1_000)))
        store.put(JobDefinition("missing", JobTrigger.FixedDelay(initialDelayMillis = 10, delayMillis = 1_000)))
        var runs = 0
        val scheduler = JobScheduler(backgroundScope)
        val handles = scheduler.restore(store) { definition ->
            if (definition.id == "missing") null else Job { runs++ }
        }
        assertEquals(1, handles.size)
        advanceTimeBy(10)
        runCurrent()
        assertEquals(1, runs)
        scheduler.close()
    }

    @Test
    fun persistsDefinitionsAcrossReopenAndRejectsCorruption() = runTest {
        val root = FileSystem.SYSTEM_TEMPORARY_DIRECTORY /
            "kotandem-job-store-${Random.nextLong().toString(16)}"
        val path = root / "jobs.json"
        try {
            val store = FileJobStore(path)
            val cron = JobDefinition(
                id = "nightly",
                trigger = JobTrigger.Cron("0 0 3 * * *", utcOffsetMinutes = 480),
                policy = JobPolicy(maxRetries = 2, timeoutMillis = 5_000),
            )
            val delay = JobDefinition("cleanup", JobTrigger.FixedDelay(delayMillis = 100))
            store.put(cron)
            store.put(delay)
            assertEquals(listOf("cleanup", "nightly"), store.list().map { it.id })
            assertEquals(cron, store.get("nightly"))
            assertNull(store.get("missing"))

            val reopened = FileJobStore(path)
            assertEquals(cron, reopened.get("nightly"))
            assertEquals(delay, reopened.get("cleanup"))
            assertTrue(reopened.remove("cleanup"))
            assertFalse(reopened.remove("cleanup"))
            assertEquals(listOf("nightly"), FileJobStore(path).list().map { it.id })

            localFileSystem().write(path) { writeUtf8("not valid job json") }
            assertFailsWith<IllegalStateException> { reopened.list() }
        } finally {
            localFileSystem().deleteRecursively(root, mustExist = false)
        }
    }
}
