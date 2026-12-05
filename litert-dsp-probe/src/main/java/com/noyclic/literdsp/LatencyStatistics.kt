package com.noyclic.literdsp

import kotlin.math.ceil
import kotlin.math.sqrt
import java.util.Locale

/**
 * Immutable latency summary. All values are milliseconds unless a property says otherwise.
 * Samples are copied and sorted to avoid callers accidentally changing percentile calculations.
 */
data class LatencyStatistics(
    val sampleCount: Int,
    val minMs: Double,
    val medianMs: Double,
    val p90Ms: Double,
    val p95Ms: Double,
    val maxMs: Double,
    val meanMs: Double,
    val standardDeviationMs: Double,
    val totalMs: Double
) {
    init {
        require(sampleCount > 0) { "A latency summary requires at least one sample." }
        require(listOf(
            minMs, medianMs, p90Ms, p95Ms, maxMs, meanMs, standardDeviationMs, totalMs
        ).all { it.isFinite() && it >= 0.0 }) { "Latency values must be finite and non-negative." }
        require(minMs <= medianMs && medianMs <= p90Ms && p90Ms <= p95Ms && p95Ms <= maxMs) {
            "Latency percentiles must be monotonic."
        }
    }

    fun toLines(): List<String> = listOf(
        "samples=$sampleCount",
        "minMs=${format(minMs)}",
        "medianMs=${format(medianMs)}",
        "p90Ms=${format(p90Ms)}",
        "p95Ms=${format(p95Ms)}",
        "maxMs=${format(maxMs)}",
        "meanMs=${format(meanMs)}",
        "standardDeviationMs=${format(standardDeviationMs)}",
        "totalMs=${format(totalMs)}"
    )

    private fun format(value: Double): String = "%.3f".format(Locale.ROOT, value)

    companion object {
        fun fromNanos(samplesNanos: LongArray): LatencyStatistics {
            require(samplesNanos.isNotEmpty()) { "No latency samples supplied." }
            require(samplesNanos.all { it > 0L }) { "Latency samples must be positive." }
            val sorted = samplesNanos.copyOf().apply { sort() }
            val values = sorted.map { it / 1_000_000.0 }
            val mean = values.average()
            val variance = values.map { (it - mean) * (it - mean) }.average()
            return LatencyStatistics(
                sampleCount = values.size,
                minMs = values.first(),
                medianMs = median(values),
                p90Ms = percentile(values, 0.90),
                p95Ms = percentile(values, 0.95),
                maxMs = values.last(),
                meanMs = mean,
                standardDeviationMs = sqrt(variance),
                totalMs = values.sum()
            )
        }

        fun fromMilliseconds(samples: List<Double>): LatencyStatistics {
            require(samples.isNotEmpty()) { "No latency samples supplied." }
            require(samples.all { it.isFinite() && it > 0.0 }) {
                "Latency samples must be finite and positive."
            }
            return fromNanos(LongArray(samples.size) {
                (samples[it] * 1_000_000.0).toLong().coerceAtLeast(1L)
            })
        }

        private fun median(sorted: List<Double>): Double {
            val middle = sorted.size / 2
            return if (sorted.size % 2 == 1) sorted[middle]
            else (sorted[middle - 1] + sorted[middle]) / 2.0
        }

        /** Nearest-rank percentile: rank = ceil(p * n), clamped to the available range. */
        private fun percentile(sorted: List<Double>, fraction: Double): Double {
            val position = ceil(fraction * sorted.size).toInt() - 1
            return sorted[position.coerceIn(0, sorted.lastIndex)]
        }
    }
}

/** Utility kept independent from timing sources so unit tests can exercise boundary cases. */
object LatencySampleValidator {
    fun validate(
        samplesNanos: LongArray,
        minimum: Int = 1,
        maximum: Int = DiagnosticLimits.MAX_ITERATIONS
    ) {
        require(minimum >= 1) { "Minimum sample count must be positive." }
        require(maximum >= minimum) { "Maximum sample count cannot be below minimum." }
        require(samplesNanos.size in minimum..maximum) {
            "Expected $minimum..$maximum samples, got ${samplesNanos.size}."
        }
        require(samplesNanos.all { it > 0L }) { "Every sample must be greater than zero." }
    }
}
