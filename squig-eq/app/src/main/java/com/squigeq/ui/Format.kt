package com.squigeq.ui

import java.util.Locale
import kotlin.math.roundToInt

fun formatFrequency(freq: Double): String = when {
    freq < 1000.0 -> String.format(Locale.US, "%.0f Hz", freq)
    freq < 10000.0 -> String.format(Locale.US, "%.2f kHz", freq / 1000.0)
    else -> String.format(Locale.US, "%.1f kHz", freq / 1000.0)
}

fun formatFrequencyShort(freq: Double): String = when {
    freq < 1000.0 -> String.format(Locale.US, "%.0f", freq)
    freq < 10000.0 -> String.format(Locale.US, "%.1fk", freq / 1000.0)
    else -> String.format(Locale.US, "%.0fk", freq / 1000.0)
}

fun formatGain(gain: Double): String = String.format(Locale.US, "%+.1f dB", gain)

fun formatGainValue(gain: Double): String = String.format(Locale.US, "%+.2f", gain)

fun formatQ(q: Double): String = String.format(Locale.US, "%.2f", q)

fun formatPreamp(preamp: Double): String = String.format(Locale.US, "%.1f dB", preamp)

fun formatDb(value: Double, decimals: Int = 1): String =
    String.format(Locale.US, "%.${decimals}f", value)

/** Accepts "1k", "1.5kHz", "1000", "1000 Hz", and comma decimals. */
fun parseFrequency(input: String): Double? {
    var text = input.trim().lowercase().replace(",", ".")
    var multiplier = 1.0
    when {
        text.endsWith("khz") -> {
            multiplier = 1000.0
            text = text.removeSuffix("khz")
        }
        text.endsWith("k") -> {
            multiplier = 1000.0
            text = text.removeSuffix("k")
        }
        text.endsWith("hz") -> text = text.removeSuffix("hz")
    }
    val number = text.trim().toDoubleOrNull() ?: return null
    return number * multiplier
}

fun roundToStep(value: Double, step: Double): Double =
    (value / step).roundToInt() * step
