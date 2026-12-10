package com.squigeq.model

import kotlin.math.pow

/**
 * The three parametric filter shapes the app can render and export.
 * [powerampType] is Poweramp Equalizer's numeric band type; [apoName] is the
 * token Equalizer APO expects.
 */
enum class FilterType(
    val shortLabel: String,
    val displayName: String,
    val powerampType: Int,
    val apoName: String,
) {
    PEAK("PK", "Peaking", 3, "PK"),
    LOW_SHELF("LSQ", "Low Shelf", 4, "LSQ"),
    HIGH_SHELF("HSQ", "High Shelf", 5, "HSQ");

    companion object {
        fun fromLabel(label: String): FilterType =
            entries.firstOrNull { it.name.equals(label, true) || it.shortLabel.equals(label, true) } ?: PEAK
    }
}

data class Band(
    val id: Long,
    val type: FilterType = FilterType.PEAK,
    val freq: Double = 1000.0,
    val gain: Double = 0.0,
    val q: Double = 1.4,
    val enabled: Boolean = true,
) {
    fun clamped(): Band = copy(
        freq = freq.coerceIn(BandLimits.MIN_FREQ, BandLimits.MAX_FREQ),
        gain = gain.coerceIn(-BandLimits.MAX_GAIN, BandLimits.MAX_GAIN),
        q = q.coerceIn(BandLimits.MIN_Q, BandLimits.MAX_Q),
    )
}

object BandLimits {
    const val MIN_FREQ = 20.0
    const val MAX_FREQ = 20000.0
    const val MIN_GAIN = -24.0
    const val MAX_GAIN = 24.0
    const val MIN_Q = 0.2
    const val MAX_Q = 20.0

    const val SAMPLE_RATE = 48000.0

    const val DEFAULT_BAND_COUNT = 20
    const val MAX_BANDS = 31

    const val STANDARD_MAX_GAIN = 12.0
    const val STANDARD_MAX_Q = 8.0
    const val FORCE_MAX_GAIN = 24.0
    const val FORCE_MAX_Q = 15.0

    // The standard solver is deliberately gentler than the manual band limits:
    // broader filters, lower gain, and more smoothing than Force Match.
    const val STANDARD_SOLVER_MAX_GAIN = 10.0
    const val STANDARD_SOLVER_MAX_Q = 5.0
    const val STANDARD_SOLVER_TOLERANCE = 1.25
    const val STANDARD_SMOOTHING_OCTAVES = 1.0 / 4.0

    const val MIN_LIMIT_FREQ = 1000.0
    const val MAX_LIMIT_FREQ = MAX_FREQ
    const val DEFAULT_CORRECTION_LIMIT = 15_000.0
}

/** Log-spaced flat band set, used as the editor's starting point and by Reset. */
fun defaultBands(
    count: Int = BandLimits.DEFAULT_BAND_COUNT,
    maxFreq: Double = BandLimits.MAX_FREQ,
): List<Band> {
    val n = count.coerceIn(1, BandLimits.MAX_BANDS)
    val top = maxFreq.coerceIn(BandLimits.MIN_FREQ, BandLimits.MAX_FREQ)
    val ratio = top / BandLimits.MIN_FREQ
    return List(n) { i ->
        val t = if (n == 1) 0.0 else i.toDouble() / (n - 1)
        Band(
            id = i + 1L,
            freq = BandLimits.MIN_FREQ * ratio.pow(t),
            gain = 0.0,
            q = 1.41,
        )
    }
}
