package com.squigeq.dsp

import com.squigeq.model.Band
import com.squigeq.model.BandLimits
import com.squigeq.model.FilterType
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Greedy + coordinate-descent parametric EQ solver.
 *
 * The correction curve is the target minus the measured response. Bands are
 * placed one at a time on the strongest remaining error peak, given an initial
 * Q estimated from the peak's half-gain width, then refined against the sum of
 * every other band. A final global descent and a re-seed pass clean up the
 * local minima the greedy placement leaves behind.
 *
 * Standard mode smooths the error first (1/6 octave) and caps gain/Q at
 * 12 dB / 8. Force mode works on the raw error with 24 dB / 15 limits.
 * Both start at [Config.startBands] and grow to [Config.maxBands] only while
 * the residual is above [Config.toleranceDb].
 */
class AutoEqSolver(private val sampleRate: Double = BandLimits.SAMPLE_RATE) {

    data class Config(
        val force: Boolean,
        val startBands: Int = BandLimits.DEFAULT_BAND_COUNT,
        val maxBands: Int = BandLimits.MAX_BANDS,
        val toleranceDb: Double = if (force) 0.5 else BandLimits.STANDARD_SOLVER_TOLERANCE,
        val smoothingOctaves: Double = if (force) 0.0 else BandLimits.STANDARD_SMOOTHING_OCTAVES,
        val maxGainDb: Double = if (force) BandLimits.FORCE_MAX_GAIN else BandLimits.STANDARD_SOLVER_MAX_GAIN,
        val maxQ: Double = if (force) BandLimits.FORCE_MAX_Q else BandLimits.STANDARD_SOLVER_MAX_Q,
        val minQ: Double = 0.3,
        /** No correction is attempted above this frequency. */
        val limitHz: Double = BandLimits.MAX_FREQ,
    )

    data class Result(
        val bands: List<Band>,
        val maxErrorDb: Double,
        val rmsErrorDb: Double,
        val placedBands: Int,
    )

    /**
     * Entry point for the 512-point curves used by the graph. The solver runs
     * on the coarser [FreqGrid.OPT] grid, so both curves are resampled first.
     */
    fun solveDisplay(
        raw: DoubleArray,
        target: DoubleArray,
        config: Config,
        onProgress: (Int) -> Unit = {},
    ): Result {
        require(raw.size == FreqGrid.DISPLAY.size && target.size == FreqGrid.DISPLAY.size) {
            "display curves must match the graph grid"
        }
        val freqs = FreqGrid.OPT.freqs
        return solve(
            CurveMath.resample(raw, FreqGrid.DISPLAY.freqs, freqs),
            CurveMath.resample(target, FreqGrid.DISPLAY.freqs, freqs),
            freqs,
            config,
            onProgress,
        )
    }

    fun solve(
        raw: DoubleArray,
        target: DoubleArray,
        freqs: DoubleArray,
        config: Config,
        onProgress: (Int) -> Unit = {},
    ): Result {
        require(raw.size == target.size && target.size == freqs.size) {
            "raw, target and freqs must share a length"
        }
        require(freqs.size >= 8) { "Frequency grid is too small" }

        val n = freqs.size
        val grid = GridData(freqs)
        val error = DoubleArray(n) { target[it] - raw[it] }
        val design = if (config.smoothingOctaves > 0.0) {
            CurveMath.fractionalOctaveSmooth(error, freqs, 1.0 / config.smoothingOctaves)
        } else {
            error.copyOf()
        }

        val limit = config.limitHz.coerceIn(freqs.first(), freqs.last())
        if (limit < freqs.last()) {
            for (i in freqs.indices) {
                if (freqs[i] > limit) design[i] = 0.0
            }
        }

        val initialMax = maxAbs(design)
        if (initialMax <= config.toleranceDb) {
            return Result(emptyList(), initialMax, rms(design), 0)
        }

        val total = DoubleArray(n)
        val bands = ArrayList<Band>()
        var nextId = 1L
        val start = config.startBands.coerceIn(1, config.maxBands)
        var guard = 0

        while (bands.size < config.maxBands && guard++ <= config.maxBands + 8) {
            val residual = DoubleArray(n) { design[it] - total[it] }
            val maxAbs = maxAbs(residual)
            if (bands.size >= start && maxAbs <= config.toleranceDb) break
            if (bands.isNotEmpty() && maxAbs <= config.toleranceDb * 0.5) break

            val candidate = pickCandidate(residual, freqs, bands, config) ?: break
            var band = Band(
                id = nextId++,
                type = FilterType.PEAK,
                freq = candidate.freq,
                gain = candidate.gain.coerceIn(-config.maxGainDb, config.maxGainDb),
                q = candidate.q.coerceIn(config.minQ, config.maxQ),
            )
            band = optimizeBand(band, total, design, grid, config, coarse = true)
            if (abs(band.gain) < 0.05) break
            bands.add(band)
            grid.add(band, total, 1.0)
            if (bands.size % 4 == 0) {
                refine(bands, total, design, grid, config, rounds = 2, coarse = true)
            }
            onProgress(bands.size)
        }

        if (bands.isNotEmpty()) {
            refine(bands, total, design, grid, config, rounds = if (config.force) 10 else 8, coarse = false)
            reseed(bands, total, design, grid, config, freqs, passes = 2)
            convertOuterShelves(bands, total, design, grid, config)
            refine(bands, total, design, grid, config, rounds = 4, coarse = false)
        }

        var surviving = bands.filter { abs(it.gain) >= 0.1 }
        if (surviving.isNotEmpty() && surviving.size < bands.size) {
            val prunedTotal = DoubleArray(n)
            for (band in surviving) grid.add(band, prunedTotal, 1.0)
            val mutable = surviving.toMutableList()
            refine(mutable, prunedTotal, design, grid, config, rounds = 2, coarse = false)
            surviving = mutable.filter { abs(it.gain) >= 0.1 }
        }

        val finalBands = surviving
            .sortedBy { it.freq }
            .map {
                it.copy(
                    freq = roundTo(it.freq, 1),
                    gain = roundTo(it.gain, 2),
                    q = roundTo(it.q, 3),
                    enabled = true,
                )
            }

        val finalTotal = DoubleArray(n)
        for (band in finalBands) grid.add(band, finalTotal, 1.0)
        var maxError = 0.0
        var sumSquares = 0.0
        for (i in 0 until n) {
            val d = design[i] - finalTotal[i]
            maxError = max(maxError, abs(d))
            sumSquares += d * d
        }

        return Result(
            bands = finalBands,
            maxErrorDb = maxError,
            rmsErrorDb = sqrt(sumSquares / n),
            placedBands = bands.size,
        )
    }

    private fun refine(
        bands: MutableList<Band>,
        total: DoubleArray,
        target: DoubleArray,
        grid: GridData,
        config: Config,
        rounds: Int,
        coarse: Boolean,
    ) {
        for (r in 0 until rounds) {
            for (i in bands.indices) {
                val old = bands[i]
                grid.add(old, total, -1.0)
                val refined = optimizeBand(old, total, target, grid, config, coarse)
                bands[i] = refined
                grid.add(refined, total, 1.0)
            }
        }
    }

    /**
     * Removes each band in turn and re-places it on the strongest error peak of
     * the remaining set. Keeps whichever of the two lowers the error, which is
     * what lets the solver escape a greedy placement that later bands made
     * redundant.
     */
    private fun reseed(
        bands: MutableList<Band>,
        total: DoubleArray,
        target: DoubleArray,
        grid: GridData,
        config: Config,
        freqs: DoubleArray,
        passes: Int,
    ) {
        if (bands.size < 3) return
        repeat(passes) {
            for (i in bands.indices) {
                val old = bands[i]
                grid.add(old, total, -1.0)
                val residual = DoubleArray(freqs.size) { target[it] - total[it] }
                val others = bands.filterIndexed { index, _ -> index != i }
                val candidate = pickCandidate(residual, freqs, others, config)
                if (candidate == null) {
                    bands[i] = old
                    grid.add(old, total, 1.0)
                    continue
                }
                var trial = Band(
                    id = old.id,
                    type = FilterType.PEAK,
                    freq = candidate.freq,
                    gain = candidate.gain.coerceIn(-config.maxGainDb, config.maxGainDb),
                    q = candidate.q.coerceIn(config.minQ, config.maxQ),
                )
                trial = optimizeBand(trial, total, target, grid, config, coarse = false)
                val chosen = if (grid.sse(trial, total, target) < grid.sse(old, total, target)) trial else old
                bands[i] = chosen
                grid.add(chosen, total, 1.0)
            }
        }
    }

    private fun convertOuterShelves(
        bands: MutableList<Band>,
        total: DoubleArray,
        target: DoubleArray,
        grid: GridData,
        config: Config,
    ) {
        if (bands.size < 2) return
        bands.sortBy { it.freq }

        val low = bands.first()
        if (low.type == FilterType.PEAK && low.freq < 800.0) {
            grid.add(low, total, -1.0)
            var trial = low.copy(type = FilterType.LOW_SHELF, q = low.q.coerceAtLeast(0.5))
            trial = optimizeBand(trial, total, target, grid, config, coarse = false)
            val chosen = if (grid.sse(trial, total, target) < grid.sse(low, total, target) * 0.995) trial else low
            bands[0] = chosen
            grid.add(chosen, total, 1.0)
        }

        val high = bands.last()
        if (high.type == FilterType.PEAK && high.freq > 1500.0) {
            grid.add(high, total, -1.0)
            var trial = high.copy(type = FilterType.HIGH_SHELF, q = high.q.coerceAtLeast(0.5))
            trial = optimizeBand(trial, total, target, grid, config, coarse = false)
            val chosen = if (grid.sse(trial, total, target) < grid.sse(high, total, target) * 0.995) trial else high
            bands[bands.lastIndex] = chosen
            grid.add(chosen, total, 1.0)
        }
    }

    private fun optimizeBand(
        initial: Band,
        others: DoubleArray,
        target: DoubleArray,
        grid: GridData,
        config: Config,
        coarse: Boolean,
    ): Band {
        var best = initial
        var bestSse = grid.sse(best, others, target)
        var gainStep = if (coarse) (if (config.force) 6.0 else 3.0) else 0.5
        var qStep = if (coarse) 1.50 else 1.08
        var freqStep = if (coarse) 1.10 else 1.02
        val rounds = if (coarse) 6 else 5

        repeat(rounds) {
            for (direction in intArrayOf(-1, 1)) {
                val gain = (best.gain + direction * gainStep).coerceIn(-config.maxGainDb, config.maxGainDb)
                val candidate = best.copy(gain = gain)
                val sse = grid.sse(candidate, others, target)
                if (sse < bestSse) {
                    bestSse = sse
                    best = candidate
                }
            }
            for (factor in doubleArrayOf(1.0 / qStep, qStep)) {
                val q = (best.q * factor).coerceIn(config.minQ, config.maxQ)
                val candidate = best.copy(q = q)
                val sse = grid.sse(candidate, others, target)
                if (sse < bestSse) {
                    bestSse = sse
                    best = candidate
                }
            }
            for (factor in doubleArrayOf(1.0 / freqStep, freqStep)) {
                val maxFreq = min(BandLimits.MAX_FREQ, config.limitHz)
                    .coerceAtLeast(BandLimits.MIN_FREQ)
                val freq = (best.freq * factor).coerceIn(BandLimits.MIN_FREQ, maxFreq)
                val candidate = best.copy(freq = freq)
                val sse = grid.sse(candidate, others, target)
                if (sse < bestSse) {
                    bestSse = sse
                    best = candidate
                }
            }
            gainStep *= 0.62
            qStep = 1.0 + (qStep - 1.0) * 0.62
            freqStep = 1.0 + (freqStep - 1.0) * 0.62
        }
        return best
    }

    private data class Candidate(val freq: Double, val gain: Double, val q: Double)

    private fun pickCandidate(
        residual: DoubleArray,
        freqs: DoubleArray,
        bands: List<Band>,
        config: Config,
    ): Candidate? {
        val n = residual.size
        if (n < 3) return null
        val last = freqs.indexOfLast { it <= config.limitHz }
        if (last < 2) return null
        val peaks = ArrayList<Int>(n)
        for (i in 0..last) {
            val magnitude = abs(residual[i])
            if (magnitude < 0.02) continue
            val left = if (i == 0) -1.0 else abs(residual[i - 1])
            val right = if (i >= last) -1.0 else abs(residual[i + 1])
            if (magnitude >= left && magnitude >= right) peaks.add(i)
        }
        if (peaks.isEmpty()) return null
        peaks.sortByDescending { abs(residual[it]) }

        val chosen = peaks.firstOrNull { index ->
            bands.none { sameRegion(freqs[index], it.freq) }
        } ?: if (config.force) peaks.first() else return null

        val peak = abs(residual[chosen])
        val sign = if (residual[chosen] >= 0.0) 1.0 else -1.0
        var low = chosen
        while (low > 0 && sign * residual[low - 1] > peak * 0.5) low--
        var high = chosen
        while (high < last && sign * residual[high + 1] > peak * 0.5) high++

        val fLow = freqs[low]
        val fHigh = freqs[high]
        val bandwidth = (fHigh - fLow).coerceAtLeast(freqs[chosen] * 0.05)
        val q = (freqs[chosen] / bandwidth).coerceIn(0.3, 15.0)
        return Candidate(freqs[chosen], residual[chosen], q)
    }

    private fun sameRegion(a: Double, b: Double): Boolean =
        abs(ln(a / b) / ln(2.0)) < 0.10

    private inner class GridData(val freqs: DoubleArray) {
        val n = freqs.size
        val c1 = DoubleArray(n) { cos(2.0 * PI * freqs[it] / sampleRate) }
        val s1 = DoubleArray(n) { sin(2.0 * PI * freqs[it] / sampleRate) }
        val c2 = DoubleArray(n) { cos(4.0 * PI * freqs[it] / sampleRate) }
        val s2 = DoubleArray(n) { sin(4.0 * PI * freqs[it] / sampleRate) }

        fun add(band: Band, destination: DoubleArray, sign: Double) {
            if (!band.enabled || abs(band.gain) < 1e-9) return
            val biquad = BiquadDesign.design(band.type, band.freq, band.gain, band.q, sampleRate)
            for (i in 0 until n) {
                destination[i] += sign * biquad.magnitudeDb(c1[i], s1[i], c2[i], s2[i])
            }
        }

        fun sse(band: Band, others: DoubleArray, target: DoubleArray): Double {
            if (!band.enabled || abs(band.gain) < 1e-9) {
                var sum = 0.0
                for (i in 0 until n) {
                    val d = target[i] - others[i]
                    sum += d * d
                }
                return sum
            }
            val biquad = BiquadDesign.design(band.type, band.freq, band.gain, band.q, sampleRate)
            var sum = 0.0
            for (i in 0 until n) {
                val d = target[i] - others[i] - biquad.magnitudeDb(c1[i], s1[i], c2[i], s2[i])
                sum += d * d
            }
            return sum
        }
    }

    private fun maxAbs(values: DoubleArray): Double {
        var result = 0.0
        for (value in values) {
            val magnitude = abs(value)
            if (magnitude > result) result = magnitude
        }
        return result
    }

    private fun rms(values: DoubleArray): Double {
        if (values.isEmpty()) return 0.0
        var sum = 0.0
        for (value in values) sum += value * value
        return sqrt(sum / values.size)
    }

    private fun roundTo(value: Double, decimals: Int): Double {
        var factor = 1.0
        repeat(decimals) { factor *= 10.0 }
        return round(value * factor) / factor
    }
}
