package io.kotandem.scheduler.job

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Project Name: KoTandem
 * Class Name: InMemoryJobLock
 * Description: 单进程内用协程互斥保护的内存 Job 租约实现，验证过期回收与版本围栏，不跨实例或重启共享。
 *
 * 所有时间由调用方传入；同一时刻只有一个租约持有者，租约到期后可被下一次 [acquire] 回收。
 */
class InMemoryJobLock : JobLock {
    private val mutex = Mutex()
    private val leases = mutableMapOf<String, JobLease>()
    private var nextLeaseSequence = 0L
    private var nextVersion = 0L

    override suspend fun acquire(key: String, nowMillis: Long, leaseMillis: Long): JobLease? {
        require(key.isNotBlank()) { "Invalid job lock key" }
        require(leaseMillis > 0) { "Invalid job lock leaseMillis" }
        return mutex.withLock {
            val current = leases[key]
            if (current != null && current.leaseUntilMillis > nowMillis) return@withLock null
            val lease = JobLease(
                key = key,
                leaseId = "lease-${++nextLeaseSequence}",
                version = ++nextVersion,
                leaseUntilMillis = addBounded(nowMillis, leaseMillis),
            )
            leases[key] = lease
            lease
        }
    }

    override suspend fun renew(lease: JobLease, nowMillis: Long, leaseMillis: Long): JobLease? {
        require(leaseMillis > 0) { "Invalid job lock leaseMillis" }
        return mutex.withLock {
            val current = activeLease(lease, nowMillis) ?: return@withLock null
            val renewed = JobLease(
                key = current.key,
                leaseId = "lease-${++nextLeaseSequence}",
                version = ++nextVersion,
                leaseUntilMillis = addBounded(nowMillis, leaseMillis),
            )
            leases[renewed.key] = renewed
            renewed
        }
    }

    override suspend fun release(lease: JobLease, nowMillis: Long): Boolean = mutex.withLock {
        if (activeLease(lease, nowMillis) == null) return@withLock false
        leases.remove(lease.key)
        true
    }

    /** 返回仍由 [lease] 持有的当前记录；leaseId、version 不匹配或任一过期时刻已到则返回 null。 */
    private fun activeLease(lease: JobLease, nowMillis: Long): JobLease? {
        val current = leases[lease.key] ?: return null
        if (current.leaseId != lease.leaseId || current.version != lease.version) return null
        if (current.leaseUntilMillis <= nowMillis || lease.leaseUntilMillis <= nowMillis) return null
        return current
    }

    private fun addBounded(nowMillis: Long, leaseMillis: Long): Long =
        if (nowMillis > Long.MAX_VALUE - leaseMillis) Long.MAX_VALUE else nowMillis + leaseMillis
}
