package io.kotandem.scheduler.job

/**
 * 一次获取或续租签发的 Job 互斥租约。[leaseId] 唯一标识本次签发，[version] 随每次签发递增；
 * 租约在 `nowMillis < leaseUntilMillis` 时有效，到达该时刻即过期并可被其它持有者回收。
 */
data class JobLease(
    /** 该租约保护的互斥键。 */
    val key: String,
    /** 本次签发的唯一租约标识；续租或回收后的新租约使用不同的值。 */
    val leaseId: String,
    /** 同一互斥键上单调递增的版本，用于拒绝迟到的续租或释放。 */
    val version: Long,
    /** 过期时刻（与调用方 nowMillis 同一 epoch 毫秒时钟）；不晚于它的租约不得续租或释放。 */
    val leaseUntilMillis: Long,
) {
    init {
        require(key.isNotBlank()) { "Invalid job lock key" }
        require(leaseId.isNotBlank()) { "Invalid job lock lease ID" }
        require(version >= 0) { "Invalid job lock lease version" }
    }
}

/**
 * 跨实例的 Job 互斥端口。实现必须原子地按 [key] 获取租约，并在续租、释放时同时核对
 * [JobLease.leaseId]、[JobLease.version] 与过期时刻；已过期租约可被新持有者回收并签发新版本，
 * 迟到的旧租约不得影响新持有者。端口不等待已有持有者，[acquire] 被占用时立即返回 null。
 * [nowMillis] 为调用方提供的 epoch 毫秒时钟：`nowMillis >= leaseUntilMillis` 即视为过期。
 * 实现可以抛出非取消异常表示协调存储故障；调度器会把这类获取失败报告为 SKIPPED 而不执行任务。
 */
interface JobLock {
    /** 尝试获取 [key] 的租约，成功时租约持续 [leaseMillis] 毫秒；已有未过期租约时返回 null 且不改变它。 */
    suspend fun acquire(key: String, nowMillis: Long, leaseMillis: Long): JobLease?

    /**
     * 只有 [lease] 仍是 [key] 的当前有效租约时才从 [nowMillis] 起续期 [leaseMillis] 毫秒，
     * 返回新签发的租约（新的 leaseId 与更大的 version，旧租约立即失效）；过期或已被回收时返回 null。
     */
    suspend fun renew(lease: JobLease, nowMillis: Long, leaseMillis: Long): JobLease?

    /** 只有 [lease] 仍是 [key] 的当前有效租约时才释放并返回 true；过期或已被回收时返回 false 且无副作用。 */
    suspend fun release(lease: JobLease, nowMillis: Long): Boolean
}
