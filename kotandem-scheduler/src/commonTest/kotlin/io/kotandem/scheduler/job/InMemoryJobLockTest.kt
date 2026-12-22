package io.kotandem.scheduler.job

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest

/**
 * Project Name: KoTandem
 * Class Name: InMemoryJobLockTest
 * Description: 验证内存 Job 锁的互斥获取、续租轮换、版本围栏、过期回收和参数校验。
 */
class InMemoryJobLockTest {
    @Test
    fun acquireIsExclusiveAndReleaseAllowsReacquireWithANewFence() = runTest {
        val lock = InMemoryJobLock()
        val first = assertNotNull(lock.acquire("job", nowMillis = 1_000, leaseMillis = 500))
        assertEquals("job", first.key)
        assertEquals(1_000L + 500L, first.leaseUntilMillis)
        assertNull(lock.acquire("job", nowMillis = 1_000, leaseMillis = 500))
        val otherKey = assertNotNull(lock.acquire("other", nowMillis = 1_000, leaseMillis = 500))
        assertTrue(lock.release(otherKey, nowMillis = 1_000))
        assertTrue(lock.release(first, nowMillis = 1_000))
        assertFalse(lock.release(first, nowMillis = 1_000))
        val second = assertNotNull(lock.acquire("job", nowMillis = 1_000, leaseMillis = 500))
        assertNotEquals(first.leaseId, second.leaseId)
        assertTrue(second.version > first.version)
    }

    @Test
    fun renewRotatesTheLeaseAndRejectsTheOldFence() = runTest {
        val lock = InMemoryJobLock()
        val first = assertNotNull(lock.acquire("job", nowMillis = 100, leaseMillis = 100))
        val renewed = assertNotNull(lock.renew(first, nowMillis = 150, leaseMillis = 100))
        assertNotEquals(first.leaseId, renewed.leaseId)
        assertTrue(renewed.version > first.version)
        assertEquals(250L, renewed.leaseUntilMillis)
        assertNull(lock.renew(first, nowMillis = 150, leaseMillis = 100))
        assertFalse(lock.release(first, nowMillis = 150))
        assertNull(lock.acquire("job", nowMillis = 249, leaseMillis = 100))
        val afterExpiry = assertNotNull(lock.acquire("job", nowMillis = 250, leaseMillis = 100))
        assertTrue(afterExpiry.version > renewed.version)
        assertFalse(lock.release(renewed, nowMillis = 250))
    }

    @Test
    fun expiredLeaseCanBeReclaimedAndStaleHolderCannotRenewOrRelease() = runTest {
        val lock = InMemoryJobLock()
        val first = assertNotNull(lock.acquire("job", nowMillis = 1_000, leaseMillis = 100))
        assertNull(lock.acquire("job", nowMillis = 1_099, leaseMillis = 100))
        val second = assertNotNull(lock.acquire("job", nowMillis = 1_100, leaseMillis = 100))
        assertNotEquals(first.leaseId, second.leaseId)
        assertTrue(second.version > first.version)
        assertNull(lock.renew(first, nowMillis = 1_100, leaseMillis = 100))
        assertFalse(lock.release(first, nowMillis = 1_100))
        assertTrue(lock.release(second, nowMillis = 1_100))
        val third = assertNotNull(lock.acquire("job", nowMillis = 1_100, leaseMillis = 100))
        assertTrue(third.version > second.version)
    }

    @Test
    fun renewAtTheExactExpiryMomentFails() = runTest {
        val lock = InMemoryJobLock()
        val lease = assertNotNull(lock.acquire("job", nowMillis = 50, leaseMillis = 10))
        assertNull(lock.renew(lease, nowMillis = 60, leaseMillis = 10))
        assertFalse(lock.release(lease, nowMillis = 60))
    }

    @Test
    fun invalidArgumentsAreRejected() = runTest {
        val lock = InMemoryJobLock()
        assertFailsWith<IllegalArgumentException> { lock.acquire("", nowMillis = 0, leaseMillis = 10) }
        assertFailsWith<IllegalArgumentException> { lock.acquire("key", nowMillis = 0, leaseMillis = 0) }
        assertFailsWith<IllegalArgumentException> { lock.acquire("key", nowMillis = 0, leaseMillis = -1) }
        val lease = assertNotNull(lock.acquire("key", nowMillis = 0, leaseMillis = 10))
        assertFailsWith<IllegalArgumentException> { lock.renew(lease, nowMillis = 0, leaseMillis = 0) }
        assertFailsWith<IllegalArgumentException> { JobLease("", "id", 0, 10) }
        assertFailsWith<IllegalArgumentException> { JobLease("key", " ", 0, 10) }
        assertFailsWith<IllegalArgumentException> { JobLease("key", "id", -1, 10) }
    }

    @Test
    fun concurrentAcquireGrantsExactlyOneLease() = runTest {
        val lock = InMemoryJobLock()
        val results = List(20) { async { lock.acquire("shared", nowMillis = 10, leaseMillis = 100) } }.awaitAll()
        assertEquals(1, results.count { it != null })
    }
}
