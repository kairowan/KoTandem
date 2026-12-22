package io.kotandem.monitoring.metrics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: LatencyHistogramTest
 * Description: 验证固定桶边界、累计计数、负值处理和最近秩分位数近似。
 */
class LatencyHistogramTest {
    @Test
    fun defaultBoundsCoverMillisecondsToTensOfSeconds() {
        val empty = LatencyHistogram()
        assertEquals(1L, empty.boundsMillis.first())
        assertEquals(30_000L, empty.boundsMillis.last())
        assertTrue(empty.boundsMillis.zipWithNext().all { (left, right) -> left < right })
        assertEquals(empty.boundsMillis.size + 1, empty.bucketCounts.size)
        assertEquals(0L, empty.count)
        assertEquals(0L, empty.sumMillis)
        assertEquals(0L, empty.maxMillis)
        assertTrue(empty.bucketCounts.all { it == 0L })
    }

    @Test
    fun recordUsesInclusiveUpperBoundsAndOverflowBucket() {
        val histogram = LatencyHistogram()
            .record(0)
            .record(1)
            .record(2)
            .record(5)
            .record(10)
            .record(30_000)
            .record(30_001)

        assertEquals(
            listOf(2L, 1L, 1L, 1L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 1L, 1L),
            histogram.bucketCounts,
        )
        assertEquals(7L, histogram.count)
        assertEquals(60_019L, histogram.sumMillis)
        assertEquals(30_001L, histogram.maxMillis)
        assertEquals(
            listOf(2L, 3L, 4L, 5L, 5L, 5L, 5L, 5L, 5L, 5L, 5L, 5L, 5L, 6L, 7L),
            histogram.cumulativeCounts(),
        )
    }

    @Test
    fun recordClampsNegativeDurationsAndDoesNotMutatePreviousSnapshot() {
        val original = LatencyHistogram()
        val updated = original.record(-15)
        assertEquals(1L, updated.count)
        assertEquals(1L, updated.bucketCounts[0])
        assertEquals(0L, updated.sumMillis)
        assertEquals(0L, updated.maxMillis)
        assertEquals(0L, original.count)
        assertNotEquals(original, updated)
    }

    @Test
    fun quantileUsesNearestRankBucketUpperBound() {
        val histogram = LatencyHistogram()
            .record(1)
            .record(2)
            .record(3)
            .record(10)
            .record(30_000)

        assertEquals(1L, histogram.quantileMillis(0.0))
        assertEquals(5L, histogram.quantileMillis(0.5))
        assertEquals(10L, histogram.quantileMillis(0.75))
        assertEquals(30_000L, histogram.quantileMillis(0.95))
        assertEquals(30_000L, histogram.quantileMillis(1.0))

        val withOverflow = histogram.record(40_000).record(50_000)
        assertEquals(50_000L, withOverflow.quantileMillis(0.99))
        assertEquals(50_000L, withOverflow.quantileMillis(1.0))
    }

    @Test
    fun quantileReturnsNullForEmptyHistogramAndValidatesFraction() {
        assertNull(LatencyHistogram().quantileMillis(0.5))
        assertFailsWith<IllegalArgumentException> { LatencyHistogram().quantileMillis(-0.01) }
        assertFailsWith<IllegalArgumentException> { LatencyHistogram().quantileMillis(1.01) }
        assertFailsWith<IllegalArgumentException> { LatencyHistogram().quantileMillis(Double.NaN) }
    }

    @Test
    fun customBoundsAreValidatedAndUsedForQuantiles() {
        val histogram = LatencyHistogram(boundsMillis = listOf(10, 20))
            .record(5)
            .record(10)
            .record(11)
            .record(30)
        assertEquals(listOf(2L, 1L, 1L), histogram.bucketCounts)
        assertEquals(10L, histogram.quantileMillis(0.5))
        assertEquals(20L, histogram.quantileMillis(0.75))
        assertEquals(30L, histogram.quantileMillis(1.0))

        assertFailsWith<IllegalArgumentException> { LatencyHistogram(boundsMillis = emptyList()) }
        assertFailsWith<IllegalArgumentException> { LatencyHistogram(boundsMillis = listOf(0, 1)) }
        assertFailsWith<IllegalArgumentException> { LatencyHistogram(boundsMillis = listOf(5, 5)) }
        assertFailsWith<IllegalArgumentException> { LatencyHistogram(boundsMillis = listOf(5, 1)) }
        assertFailsWith<IllegalArgumentException> { LatencyHistogram(bucketCounts = listOf(1L)) }
        assertFailsWith<IllegalArgumentException> { LatencyHistogram(bucketCounts = List(15) { -1L }) }
        assertFailsWith<IllegalArgumentException> { LatencyHistogram(sumMillis = -1) }
        assertFailsWith<IllegalArgumentException> { LatencyHistogram(maxMillis = 1) }
    }
}
