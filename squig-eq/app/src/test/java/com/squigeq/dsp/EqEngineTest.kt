package com.squigeq.dsp

import com.squigeq.model.Band
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class EqEngineTest {

    @Test
    fun correctionLimitIgnoresBandsAboveTheWall() {
        val below = Band(id = 1, freq = 1000.0, gain = 6.0, q = 1.0)
        val above = Band(id = 2, freq = 16000.0, gain = 6.0, q = 1.0)

        val onlyBelow = EqEngine.sumResponse(listOf(below), FreqGrid.DISPLAY)
        val limited = EqEngine.sumResponse(
            listOf(below, above),
            FreqGrid.DISPLAY,
            limitHz = 10_000.0,
        )
        limited.forEachIndexed { index, value ->
            assertEquals(onlyBelow[index], value, 1e-9)
        }

        val unlimited = EqEngine.sumResponse(listOf(below, above), FreqGrid.DISPLAY)
        assertTrue(unlimited.indices.any { abs(unlimited[it] - limited[it]) > 0.01 })
    }
}
