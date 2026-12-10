package com.squigeq.dsp

import com.squigeq.data.CurveParser
import com.squigeq.model.BandLimits
import com.squigeq.model.Curve
import com.squigeq.model.Point
import kotlinx.serialization.json.double
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln

class AutoEqSolverTest {

    private fun resource(name: String): String =
        checkNotNull(javaClass.classLoader?.getResourceAsStream(name)) { "Missing $name" }
            .bufferedReader()
            .use { it.readText() }

    private fun realCurves(): Triple<DoubleArray, DoubleArray, DoubleArray> {
        val left = CurveParser.parse(resource("precog_aspire1_L.txt"))
        val right = CurveParser.parse(resource("precog_aspire1_R.txt"))
        val target = CurveParser.parse(resource("harman_2019_iem.txt"))
        val frequencies = (left.points.map { it.freq } + right.points.map { it.freq }).distinct().sorted()
        val averaged = Curve(
            frequencies.map { Point(it, (left.valueAt(it) + right.valueAt(it)) / 2.0) },
        )
        val grid = FreqGrid.OPT.freqs
        return Triple(
            averaged.normalizedAt(1000.0).resample(grid),
            target.normalizedAt(1000.0).resample(grid),
            grid,
        )
    }

    private fun maxErrorInRange(
        bands: List<com.squigeq.model.Band>,
        raw: DoubleArray,
        target: DoubleArray,
        minFrequency: Double,
        maxFrequency: Double,
    ): Double {
        val response = EqEngine.sumResponse(bands, FreqGrid.OPT)
        var worst = 0.0
        for (i in FreqGrid.OPT.freqs.indices) {
            val frequency = FreqGrid.OPT.freqs[i]
            if (frequency < minFrequency || frequency > maxFrequency) continue
            worst = maxOf(worst, abs(target[i] - raw[i] - response[i]))
        }
        return worst
    }

    @Test
    fun forceModeGetsCloseWithAtMostThirtyOneBands() {
        val (raw, target, grid) = realCurves()
        val result = AutoEqSolver().solve(
            raw,
            target,
            grid,
            AutoEqSolver.Config(force = true),
        )
        assertTrue("Expected bands", result.bands.isNotEmpty())
        assertTrue("Band ceiling exceeded", result.bands.size <= BandLimits.MAX_BANDS)
        val inBand = maxErrorInRange(result.bands, raw, target, 20.0, 10000.0)
        assertTrue("In-band error was $inBand", inBand < 0.5)
        assertTrue("Max error was ${result.maxErrorDb}", result.maxErrorDb < 3.5)
        for (band in result.bands) {
            assertTrue("Gain ${band.gain}", abs(band.gain) <= BandLimits.FORCE_MAX_GAIN + 1e-6)
            assertTrue("Q ${band.q}", band.q <= BandLimits.FORCE_MAX_Q + 1e-6)
            assertTrue("Frequency ${band.freq}", band.freq in 20.0..20000.0)
        }
    }

    @Test
    fun standardModeKeepsGainAndQInsideSafeBounds() {
        val (raw, target, grid) = realCurves()
        val result = AutoEqSolver().solve(
            raw,
            target,
            grid,
            AutoEqSolver.Config(force = false),
        )
        assertTrue("Expected bands", result.bands.isNotEmpty())
        assertTrue("Band ceiling exceeded", result.bands.size <= BandLimits.MAX_BANDS)
        val inBand = maxErrorInRange(result.bands, raw, target, 20.0, 10000.0)
        assertTrue("In-band error was $inBand", inBand < 2.5)
        assertTrue("Max error was ${result.maxErrorDb}", result.maxErrorDb < 15.0)
        for (band in result.bands) {
            assertTrue("Gain ${band.gain}", abs(band.gain) <= BandLimits.STANDARD_SOLVER_MAX_GAIN + 1e-6)
            assertTrue("Q ${band.q}", band.q <= BandLimits.STANDARD_SOLVER_MAX_Q + 1e-6)
        }
    }

    @Test
    fun standardModeIsGentlerThanForce() {
        val (raw, target, grid) = realCurves()
        val standard = AutoEqSolver().solve(raw, target, grid, AutoEqSolver.Config(force = false))
        val force = AutoEqSolver().solve(raw, target, grid, AutoEqSolver.Config(force = true))

        assertTrue(standard.bands.all { abs(it.gain) <= BandLimits.STANDARD_SOLVER_MAX_GAIN + 1e-6 })
        assertTrue(standard.bands.all { it.q <= BandLimits.STANDARD_SOLVER_MAX_Q + 1e-6 })
        assertTrue(force.bands.all { abs(it.gain) <= BandLimits.FORCE_MAX_GAIN + 1e-6 })
        assertTrue(force.bands.all { it.q <= BandLimits.FORCE_MAX_Q + 1e-6 })

        val standardMaxGain = standard.bands.maxOfOrNull { abs(it.gain) } ?: 0.0
        val forceMaxGain = force.bands.maxOfOrNull { abs(it.gain) } ?: 0.0
        assertTrue("standard=$standardMaxGain force=$forceMaxGain", standardMaxGain <= forceMaxGain + 1e-6)
    }

    @Test
    fun hardLimitKeepsBandsBelowTheWall() {
        val (raw, target, grid) = realCurves()
        val result = AutoEqSolver().solve(
            raw,
            target,
            grid,
            AutoEqSolver.Config(force = true, limitHz = 10_000.0),
        )
        assertTrue(result.bands.isNotEmpty())
        assertTrue(
            "Bands above limit: ${result.bands.map { it.freq }}",
            result.bands.all { it.freq <= 10_000.0 },
        )
        assertTrue("Max error ${result.maxErrorDb}", result.maxErrorDb < 2.0)
    }

    @Test
    fun aFlatTargetNeedsNoBands() {
        val raw = DoubleArray(FreqGrid.OPT.size)
        val result = AutoEqSolver().solve(
            raw,
            raw.copyOf(),
            FreqGrid.OPT.freqs,
            AutoEqSolver.Config(force = false),
        )
        assertTrue(result.bands.isEmpty())
    }

    @Test
    fun aSingleNarrowPeakDoesNotUseTheWholeBank() {
        val grid = FreqGrid.OPT.freqs
        val raw = DoubleArray(grid.size)
        val target = DoubleArray(grid.size) {
            val distance = ln(grid[it] / 1000.0)
            6.0 * exp(-0.5 * (distance / 0.03) * (distance / 0.03))
        }
        val result = AutoEqSolver().solve(
            raw,
            target,
            grid,
            AutoEqSolver.Config(force = false),
        )
        assertTrue("Expected at least one band", result.bands.isNotEmpty())
        assertTrue("Used ${result.bands.size} bands for one peak", result.bands.size < 20)
        assertTrue("Max error was ${result.maxErrorDb}", result.maxErrorDb < 1.0)
    }

    @Test
    fun solvesThe512PointDisplayGrid() {
        val (rawOpt, targetOpt, _) = realCurves()
        val rawDisplay = CurveMath.resample(rawOpt, FreqGrid.OPT.freqs, FreqGrid.DISPLAY.freqs)
        val targetDisplay = CurveMath.resample(targetOpt, FreqGrid.OPT.freqs, FreqGrid.DISPLAY.freqs)
        val result = AutoEqSolver().solveDisplay(
            rawDisplay,
            targetDisplay,
            AutoEqSolver.Config(force = true),
        )
        assertTrue(result.bands.isNotEmpty())
        assertTrue("Max error was ${result.maxErrorDb}", result.maxErrorDb < 2.5)
    }

    @Test
    fun solverIsDeterministic() {
        val (raw, target, grid) = realCurves()
        val config = AutoEqSolver.Config(force = true)
        val first = AutoEqSolver().solve(raw, target, grid, config)
        val second = AutoEqSolver().solve(raw, target, grid, config)
        assertEquals(first.bands.size, second.bands.size)
        first.bands.zip(second.bands).forEach { (a, b) ->
            assertEquals(a.freq, b.freq, 1e-9)
            assertEquals(a.gain, b.gain, 1e-9)
            assertEquals(a.q, b.q, 1e-9)
        }
    }

    @Test
    fun solvedBandsExportCleanly() {
        val (raw, target, grid) = realCurves()
        val result = AutoEqSolver().solve(raw, target, grid, AutoEqSolver.Config(force = true))
        val preamp = EqEngine.preampFor(result.bands)
        assertTrue(preamp <= 0.0)

        val json = com.squigeq.export.PresetExporter.powerampJson("Aspire 1 (Harman)", preamp, result.bands)
        val preset = kotlinx.serialization.json.Json.parseToJsonElement(json)
            .let { it as kotlinx.serialization.json.JsonArray }[0]
            .let { it as kotlinx.serialization.json.JsonObject }
        val exported = preset["bands"] as kotlinx.serialization.json.JsonArray
        assertEquals(result.bands.size + 2, exported.size)
        assertEquals(
            preamp,
            (preset["preamp"] as kotlinx.serialization.json.JsonPrimitive).double,
            0.01,
        )

        val apo = com.squigeq.export.PresetExporter.equalizerApo("Aspire 1 (Harman)", preamp, result.bands)
        assertEquals(result.bands.size, apo.lines().count { it.startsWith("Filter ") })
        assertTrue(apo.lines().any { it.startsWith("Preamp: ") })
    }
}
