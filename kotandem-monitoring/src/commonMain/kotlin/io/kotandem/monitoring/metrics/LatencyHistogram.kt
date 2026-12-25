package io.kotandem.monitoring.metrics

import kotlin.math.ceil

/**
 * Project Name: KoTandem
 * Class Name: LatencyHistogram
 * Description: 以固定毫秒上界累计延迟，并提供桶计数、总和、最大值与分位数近似。
 *
 * 实例不可变，每次 record 返回新快照。每个边界都是对应桶的包含上界，最后还隐含一个大于最大边界的桶。
 * 分位数返回命中桶的上界（溢出桶返回观测最大值），是用于告警的近似值而不是插值结果。
 */
data class LatencyHistogram(
    val boundsMillis: List<Long> = DEFAULT_BOUNDS_MILLIS,
    val bucketCounts: List<Long> = List(boundsMillis.size + 1) { 0L },
    val sumMillis: Long = 0,
    val maxMillis: Long = 0,
) {
    init {
        require(boundsMillis.isNotEmpty()) { "Latency histogram bounds must not be empty" }
        var previous = 0L
        for (bound in boundsMillis) {
            require(bound > 0) { "Latency histogram bounds must be positive" }
            require(bound > previous) { "Latency histogram bounds must be strictly increasing" }
            previous = bound
        }
        require(bucketCounts.size == boundsMillis.size + 1) {
            "Latency histogram bucket count does not match bounds"
        }
        require(bucketCounts.all { it >= 0 }) { "Latency histogram bucket counts must not be negative" }
        require(sumMillis >= 0 && maxMillis >= 0) { "Latency histogram totals must not be negative" }
        require(maxMillis <= sumMillis) { "Latency histogram maximum exceeds its sum" }
    }

    /** 进入直方图的观测数。 */
    val count: Long get() = bucketCounts.sum()

    /** 返回把 durationMillis 记入对应桶后的新快照；负值按 0 毫秒处理。 */
    fun record(durationMillis: Long): LatencyHistogram {
        val value = durationMillis.coerceAtLeast(0)
        val found = boundsMillis.indexOfFirst { value <= it }
        val index = if (found >= 0) found else boundsMillis.size
        val updated = bucketCounts.toMutableList()
        updated[index] = updated[index] + 1
        return copy(
            bucketCounts = updated,
            sumMillis = sumMillis + value,
            maxMillis = maxOf(maxMillis, value),
        )
    }

    /** 返回每个边界及最后一个溢出桶的累计观测数，长度比 boundsMillis 多一。 */
    fun cumulativeCounts(): List<Long> = buildList(bucketCounts.size) {
        var total = 0L
        for (bucketCount in bucketCounts) {
            total += bucketCount
            add(total)
        }
    }

    /** 以最近秩返回覆盖 fraction 分位的桶上界毫秒；空直方图返回 null，溢出桶返回观测最大值。 */
    fun quantileMillis(fraction: Double): Long? {
        require(fraction in 0.0..1.0) { "Quantile fraction must be between 0 and 1" }
        val total = count
        if (total == 0L) return null
        val rank = ceil(fraction * total).toLong().coerceAtLeast(1)
        var running = 0L
        for (index in bucketCounts.indices) {
            running += bucketCounts[index]
            if (running >= rank) {
                return if (index < boundsMillis.size) boundsMillis[index] else maxMillis
            }
        }
        return maxMillis
    }

    companion object {
        /** 默认上界（毫秒）：从 1 毫秒覆盖到 30 秒，最后一个隐含桶收纳更慢的调用。 */
        val DEFAULT_BOUNDS_MILLIS: List<Long> = listOf(
            1, 2, 5, 10, 25, 50, 100, 250, 500, 1_000, 2_500, 5_000, 10_000, 30_000,
        )
    }
}
