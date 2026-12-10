package com.squigeq.export

import com.squigeq.model.Band
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

object PresetExporter {

    @Serializable
    private data class PowerampBand(
        val type: Int,
        val channels: Int,
        val frequency: Double,
        val q: Double,
        val gain: Double,
    )

    @Serializable
    private data class PowerampPreset(
        val name: String,
        val preamp: Double,
        val parametric: Boolean,
        val bands: List<PowerampBand>,
    )

    private val prettyJson = Json { prettyPrint = true }

    /**
     * Poweramp's parametric preset schema. Types are 3 = peaking, 4 = low
     * shelf, 5 = high shelf. The importer expects the first two entries to be
     * the fixed low-pass/high-pass placeholders at the spectrum's edges; they
     * carry no gain and leave the audio untouched.
     */
    fun powerampJson(name: String, preamp: Double, bands: List<Band>): String {
        val preset = PowerampPreset(
            name = name,
            preamp = roundTo(preamp, 2),
            parametric = true,
            bands = buildList {
                add(PowerampBand(type = 0, channels = 0, frequency = 20.0, q = 0.7, gain = 0.0))
                add(PowerampBand(type = 1, channels = 0, frequency = 20000.0, q = 0.7, gain = 0.0))
                bands.filter { it.enabled }
                    .sortedBy { it.freq }
                    .forEach { band ->
                        add(
                            PowerampBand(
                                type = band.type.powerampType,
                                channels = 0,
                                frequency = roundTo(band.freq, 1),
                                q = roundTo(band.q, 3),
                                gain = roundTo(band.gain, 2),
                            )
                        )
                    }
            },
        )
        return prettyJson.encodeToString(listOf(preset))
    }

    fun equalizerApo(name: String, preamp: Double, bands: List<Band>): String {
        val builder = StringBuilder()
        builder.append("# SquigEQ — ").append(name).append('\n')
        builder.append("Preamp: ").append(format(preamp, 1)).append(" dB\n")
        bands.filter { it.enabled }
            .sortedBy { it.freq }
            .forEachIndexed { index, band ->
                builder.append("Filter ").append(index + 1).append(": ON ")
                    .append(band.type.apoName)
                    .append(" Fc ").append(formatFrequency(band.freq)).append(" Hz")
                    .append(" Gain ").append(format(band.gain, 1)).append(" dB")
                    .append(" Q ").append(format(band.q, 2))
                    .append('\n')
            }
        return builder.toString()
    }

    fun safeFileName(name: String): String =
        name.replace(Regex("[^A-Za-z0-9._-]+"), "_").trim('_').ifEmpty { "squigeq_preset" }

    private fun roundTo(value: Double, decimals: Int): Double {
        var factor = 1.0
        repeat(decimals) { factor *= 10.0 }
        return (value * factor).roundToInt() / factor
    }

    private fun format(value: Double, decimals: Int): String =
        String.format(Locale.US, "%.${decimals}f", value)

    private fun formatFrequency(freq: Double): String =
        if (abs(freq - freq.roundToInt()) < 0.05) format(freq, 0) else format(freq, 1)
}
