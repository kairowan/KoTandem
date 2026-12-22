package io.kotandem.scheduler.job

import io.kotandem.scheduler.trigger.JobTrigger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * Project Name: KoTandem
 * Class Name: InMemoryJobStoreTest
 * Description: 验证内存 JobStore 的读写、覆盖、删除以及 JobDefinition 与运行时定义的往返。
 */
class InMemoryJobStoreTest {
    @Test
    fun putGetListOverwriteAndRemove() = runTest {
        val store = InMemoryJobStore()
        val beta = JobDefinition(
            id = "beta",
            trigger = JobTrigger.Cron("0 0 3 * * *", utcOffsetMinutes = 480),
            policy = JobPolicy(maxRetries = 2),
        )
        val alpha = JobDefinition(id = "alpha", trigger = JobTrigger.FixedDelay(delayMillis = 100))
        store.put(beta)
        store.put(alpha)
        assertEquals(listOf("alpha", "beta"), store.list().map { it.id })
        assertEquals(beta, store.get("beta"))
        assertNull(store.get("missing"))

        val updated = beta.copy(policy = JobPolicy(maxRetries = 5))
        store.put(updated)
        assertEquals(updated, store.get("beta"))
        assertEquals(2, store.list().size)

        assertTrue(store.remove("beta"))
        assertFalse(store.remove("beta"))
        assertNull(store.get("beta"))
        assertEquals(listOf("alpha"), store.list().map { it.id })
    }

    @Test
    fun definitionsRoundTripIntoRuntimeJobsWithoutLosingTheTrigger() = runTest {
        val trigger = JobTrigger.Cron("0 0 3 * * *", utcOffsetMinutes = 480)
        val policy = JobPolicy(timeoutMillis = 5_000, maxRetries = 1)
        val scheduled = ScheduledJob(id = "nightly", job = { _ -> }, trigger = trigger, policy = policy)
        val definition = scheduled.definition
        assertEquals(scheduled.id, definition.id)
        assertEquals(trigger, definition.trigger)
        assertEquals(policy, definition.policy)
        val restored = definition.toScheduledJob(job = { _ -> })
        assertEquals(scheduled.id, restored.id)
        assertEquals(trigger, restored.trigger)
        assertEquals(policy, restored.policy)
    }

    @Test
    fun invalidIdentifiersAreRejectedByDefinitions() {
        assertFailsWith<IllegalArgumentException> {
            JobDefinition(id = "has space", trigger = JobTrigger.FixedDelay(delayMillis = 10))
        }
        assertFailsWith<IllegalArgumentException> {
            JobDefinition(id = "", trigger = JobTrigger.FixedDelay(delayMillis = 10))
        }
        assertFailsWith<IllegalArgumentException> {
            JobDefinition(id = "x".repeat(129), trigger = JobTrigger.FixedDelay(delayMillis = 10))
        }
    }
}
