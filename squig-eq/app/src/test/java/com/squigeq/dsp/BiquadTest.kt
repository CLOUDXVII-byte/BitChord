package com.squigeq.dsp

import com.squigeq.model.Band
import com.squigeq.model.FilterType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class BiquadTest {

    @Test
    fun peakingReachesItsGainAtTheCenter() {
        val biquad = BiquadDesign.design(FilterType.PEAK, 1000.0, 6.0, 1.4)
        assertEquals(6.0, biquad.magnitudeDb(1000.0), 0.02)
    }

    @Test
    fun peakingIsFlatAwayFromTheCenter() {
        val biquad = BiquadDesign.design(FilterType.PEAK, 1000.0, 6.0, 1.4)
        assertTrue(abs(biquad.magnitudeDb(20.0)) < 0.1)
        assertTrue(abs(biquad.magnitudeDb(20000.0)) < 0.2)
    }

    @Test
    fun lowShelfReachesItsGainAtLowFrequency() {
        val biquad = BiquadDesign.design(FilterType.LOW_SHELF, 200.0, 6.0, 0.707)
        assertEquals(6.0, biquad.magnitudeDb(20.0), 0.3)
        assertTrue(abs(biquad.magnitudeDb(20000.0)) < 0.1)
    }

    @Test
    fun highShelfReachesItsGainAtHighFrequency() {
        val biquad = BiquadDesign.design(FilterType.HIGH_SHELF, 2000.0, -6.0, 0.707)
        assertEquals(-6.0, biquad.magnitudeDb(20000.0), 0.3)
        assertTrue(abs(biquad.magnitudeDb(20.0)) < 0.1)
    }

    @Test
    fun zeroGainIsAnIdentityFilter() {
        for (type in FilterType.entries) {
            val biquad = BiquadDesign.design(type, 1000.0, 0.0, 1.0)
            for (frequency in listOf(20.0, 100.0, 1000.0, 5000.0, 20000.0)) {
                assertEquals(0.0, biquad.magnitudeDb(frequency), 1e-6)
            }
        }
    }

    @Test
    fun engineSumsBandsAndPreampCancelsTheLargestBoost() {
        val bands = listOf(
            Band(1L, FilterType.PEAK, 100.0, 6.0, 1.0),
            Band(2L, FilterType.PEAK, 1000.0, 3.0, 1.4),
            Band(3L, FilterType.PEAK, 5000.0, -4.0, 2.0),
        )
        val response = EqEngine.sumResponse(bands, FreqGrid.DISPLAY)
        val maxResponse = response.maxOrNull() ?: 0.0
        assertEquals(6.0, maxResponse, 0.5)
        val preamp = EqEngine.preampFor(bands)
        assertTrue(preamp < 0.0)
        assertEquals(maxResponse, -preamp, 1e-9)
    }
}
