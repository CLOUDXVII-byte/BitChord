package com.squigeq.dsp

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln

private const val LN2 = 0.6931471805599453

object CurveMath {

    /**
     * Fractional-octave smoothing with a Gaussian kernel. [fraction] is the
     * denominator: 6 gives 1/6-octave smoothing, 0 disables it.
     */
    fun fractionalOctaveSmooth(
        values: DoubleArray,
        freqs: DoubleArray,
        fraction: Double,
    ): DoubleArray {
        require(values.size == freqs.size) { "values and freqs must match" }
        if (fraction <= 0.0) return values.copyOf()
        val n = values.size
        val halfWidth = 1.0 / (2.0 * fraction)
        val out = DoubleArray(n)
        for (i in 0 until n) {
            val center = ln(freqs[i]) / LN2
            var weighted = 0.0
            var weight = 0.0
            for (j in 0 until n) {
                val d = (ln(freqs[j]) / LN2 - center) / halfWidth
                if (abs(d) > 1.0) continue
                val w = exp(-2.0 * d * d)
                weighted += values[j] * w
                weight += w
            }
            out[i] = if (weight > 0.0) weighted / weight else values[i]
        }
        return out
    }

    /** Log-linear interpolation of a value that lives on [freqs]. */
    fun sample(values: DoubleArray, freqs: DoubleArray, freq: Double): Double {
        if (values.isEmpty()) return 0.0
        if (freq <= freqs.first()) return values.first()
        if (freq >= freqs.last()) return values.last()
        val t = (ln(freq) - ln(freqs.first())) / (ln(freqs.last()) - ln(freqs.first())) * (values.size - 1)
        val i = floor(t).toInt().coerceIn(0, values.size - 2)
        val frac = t - i
        return values[i] * (1.0 - frac) + values[i + 1] * frac
    }

    fun resample(values: DoubleArray, from: DoubleArray, to: DoubleArray): DoubleArray =
        DoubleArray(to.size) { sample(values, from, to[it]) }
}
