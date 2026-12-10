package com.squigeq.dsp

import com.squigeq.model.Band
import com.squigeq.model.BandLimits
import kotlin.math.abs
import kotlin.math.max

object EqEngine {

    /** Sum of every enabled band's dB magnitude on [grid]. */
    fun sumResponse(
        bands: List<Band>,
        grid: FreqGrid,
        limitHz: Double = BandLimits.MAX_FREQ,
    ): DoubleArray {
        val out = DoubleArray(grid.size)
        for (band in bands) {
            if (!band.enabled || band.freq > limitHz || abs(band.gain) < 1e-9) continue
            val biquad = BiquadDesign.design(band.type, band.freq, band.gain, band.q)
            for (i in out.indices) {
                out[i] += biquad.magnitudeDb(grid.cos1[i], grid.sin1[i], grid.cos2[i], grid.sin2[i])
            }
        }
        return out
    }

    /**
     * The preamp that keeps the loudest boosted frequency at or below 0 dBFS.
     * A response with no boost needs no attenuation, hence the max(0, ...).
     */
    fun preampFor(
        bands: List<Band>,
        grid: FreqGrid = FreqGrid.DISPLAY,
        limitHz: Double = BandLimits.MAX_FREQ,
    ): Double = -max(0.0, sumResponse(bands, grid, limitHz).maxOrNull() ?: 0.0)
}
