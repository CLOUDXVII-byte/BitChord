package com.squigeq.model

import kotlin.math.ln

data class Point(val freq: Double, val db: Double)

/**
 * A measured or target frequency response, kept in log-frequency order.
 * Interpolation is linear in log10(f), which is the way the measurement is
 * plotted and the way the ear resolves pitch.
 */
class Curve(points: List<Point>) {
    init {
        require(points.size >= 2) { "A curve needs at least two points" }
    }

    val points: List<Point> = points.sortedBy { it.freq }

    fun valueAt(freq: Double): Double {
        val first = points.first()
        val last = points.last()
        if (freq <= first.freq) return first.db
        if (freq >= last.freq) return last.db
        var lo = 0
        var hi = points.lastIndex
        while (hi - lo > 1) {
            val mid = (lo + hi) ushr 1
            if (points[mid].freq <= freq) lo = mid else hi = mid
        }
        val a = points[lo]
        val b = points[hi]
        val t = if (b.freq <= a.freq) 0.0 else (ln(freq) - ln(a.freq)) / (ln(b.freq) - ln(a.freq))
        return a.db + t * (b.db - a.db)
    }

    fun normalizedAt(refFreq: Double = 1000.0): NormalizedCurve =
        NormalizedCurve(this, valueAt(refFreq), refFreq)
}

/**
 * A curve shifted so that [refFreq] sits at 0 dB. Keeping the absolute level in
 * [referenceDb] lets the graph switch between a relative view and an SPL view
 * without refetching or re-normalising anything.
 */
class NormalizedCurve(
    val curve: Curve,
    val referenceDb: Double,
    val refFreq: Double,
) {
    fun relativeAt(freq: Double): Double = curve.valueAt(freq) - referenceDb

    fun resample(grid: DoubleArray): DoubleArray = DoubleArray(grid.size) { relativeAt(grid[it]) }
}
