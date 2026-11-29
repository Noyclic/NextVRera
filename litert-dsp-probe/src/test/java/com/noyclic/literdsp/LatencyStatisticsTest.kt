package com.noyclic.literdsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LatencyStatisticsTest {
    @Test
    fun computesMedianAndNearestRankTailPercentiles() {
        val result = LatencyStatistics.fromNanos(
            longArrayOf(1_000_000, 2_000_000, 3_000_000, 4_000_000)
        )
        assertEquals(4, result.sampleCount)
        assertEquals(1.0, result.minMs, 0.0001)
        assertEquals(2.5, result.medianMs, 0.0001)
        assertEquals(4.0, result.p90Ms, 0.0001)
        assertEquals(4.0, result.p95Ms, 0.0001)
        assertEquals(4.0, result.maxMs, 0.0001)
        assertEquals(2.5, result.meanMs, 0.0001)
        assertEquals(kotlin.math.sqrt(1.25), result.standardDeviationMs, 0.0001)
    }

    @Test
    fun keepsInputArrayUnmodified() {
        val original = longArrayOf(3_000_000, 1_000_000, 2_000_000)
        val before = original.copyOf()
        LatencyStatistics.fromNanos(original)
        assertTrue(original.contentEquals(before))
    }

    @Test
    fun supportsSingleSampleWithoutInventingVariance() {
        val result = LatencyStatistics.fromNanos(longArrayOf(7_500_000))
        assertEquals(1, result.sampleCount)
        assertEquals(7.5, result.medianMs, 0.0001)
        assertEquals(0.0, result.standardDeviationMs, 0.0001)
    }

    @Test
    fun rejectsEmptyOrNonPositiveSamples() {
        assertThrows(IllegalArgumentException::class.java) {
            LatencyStatistics.fromNanos(longArrayOf())
        }
        assertThrows(IllegalArgumentException::class.java) {
            LatencyStatistics.fromNanos(longArrayOf(1L, 0L))
        }
    }

    @Test
    fun validatorEnforcesBoundedIterationCount() {
        LatencySampleValidator.validate(longArrayOf(1, 2, 3), minimum = 1, maximum = 3)
        assertThrows(IllegalArgumentException::class.java) {
            LatencySampleValidator.validate(longArrayOf(1, 2, 3, 4), minimum = 1, maximum = 3)
        }
    }

    @Test
    fun formattedSummaryIsLocaleStableAndMachineReadable() {
        val result = LatencyStatistics.fromMilliseconds(listOf(1.25, 2.5, 5.0))
        val lines = result.toLines()
        assertTrue(lines.contains("samples=3"))
        assertTrue(lines.any { it == "medianMs=2.500" })
        assertTrue(lines.any { it == "p95Ms=5.000" })
    }
}
