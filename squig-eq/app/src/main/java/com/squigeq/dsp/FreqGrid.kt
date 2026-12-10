package com.squigeq.dsp

import com.squigeq.model.BandLimits
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

/**
 * A log-spaced frequency grid with the cos/sin terms every biquad magnitude
 * evaluation needs precomputed. The graph and the solver share the same shape
 * of grid, at different resolutions.
 */
class FreqGrid private constructor(val freqs: DoubleArray) {
    val size: Int = freqs.size

    val cos1 = DoubleArray(size) { cos(2.0 * PI * freqs[it] / BandLimits.SAMPLE_RATE) }
    val sin1 = DoubleArray(size) { sin(2.0 * PI * freqs[it] / BandLimits.SAMPLE_RATE) }
    val cos2 = DoubleArray(size) { cos(4.0 * PI * freqs[it] / BandLimits.SAMPLE_RATE) }
    val sin2 = DoubleArray(size) { sin(4.0 * PI * freqs[it] / BandLimits.SAMPLE_RATE) }

    companion object {
        val DISPLAY = FreqGrid(logSpace(20.0, 20000.0, 512))
        val OPT = FreqGrid(logSpace(20.0, 20000.0, 192))

        fun logSpace(min: Double, max: Double, count: Int): DoubleArray =
            DoubleArray(count) { i ->
                if (count <= 1) min
                else min * (max / min).pow(i.toDouble() / (count - 1))
            }
    }
}
