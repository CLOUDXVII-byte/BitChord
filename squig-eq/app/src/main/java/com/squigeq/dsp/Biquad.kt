package com.squigeq.dsp

import com.squigeq.model.BandLimits
import com.squigeq.model.FilterType
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A second-order section, normalised so a0 = 1:
 *
 *   H(z) = (b0 + b1 z^-1 + b2 z^-2) / (1 + a1 z^-1 + a2 z^-2)
 */
class Biquad(
    val b0: Double,
    val b1: Double,
    val b2: Double,
    val a1: Double,
    val a2: Double,
) {
    fun magnitudeDb(cos1: Double, sin1: Double, cos2: Double, sin2: Double): Double {
        val nr = b0 + b1 * cos1 + b2 * cos2
        val ni = -(b1 * sin1 + b2 * sin2)
        val dr = 1.0 + a1 * cos1 + a2 * cos2
        val di = -(a1 * sin1 + a2 * sin2)
        val num = nr * nr + ni * ni
        val den = dr * dr + di * di
        if (num <= 1e-30 || den <= 1e-30) return 0.0
        return 10.0 * log10(num / den)
    }

    fun magnitudeDb(freq: Double, fs: Double = BandLimits.SAMPLE_RATE): Double {
        val w = 2.0 * PI * freq / fs
        return magnitudeDb(cos(w), sin(w), cos(2.0 * w), sin(2.0 * w))
    }
}

/**
 * RBJ Audio EQ Cookbook coefficients, with AutoEQ's convention of using Q
 * (rather than shelf slope S) for the shelf filters:
 *
 *   alpha = sin(w0) / (2 Q)
 *
 * That is the convention Poweramp and Equalizer APO users expect from a
 * parametric preset, and it is what the AutoEQ project itself emits.
 */
object BiquadDesign {
    fun design(
        type: FilterType,
        freq: Double,
        gainDb: Double,
        q: Double,
        fs: Double = BandLimits.SAMPLE_RATE,
    ): Biquad {
        val f = freq.coerceIn(1.0, fs * 0.49)
        val qq = q.coerceAtLeast(0.01)
        val a = 10.0.pow(gainDb / 40.0)
        val w0 = 2.0 * PI * f / fs
        val cosw = cos(w0)
        val alpha = sin(w0) / (2.0 * qq)
        val sqrtA = sqrt(a)

        return when (type) {
            FilterType.PEAK -> {
                val a0 = 1.0 + alpha / a
                Biquad(
                    b0 = (1.0 + alpha * a) / a0,
                    b1 = (-2.0 * cosw) / a0,
                    b2 = (1.0 - alpha * a) / a0,
                    a1 = (-2.0 * cosw) / a0,
                    a2 = (1.0 - alpha / a) / a0,
                )
            }

            FilterType.LOW_SHELF -> {
                val a0 = (a + 1.0) + (a - 1.0) * cosw + 2.0 * sqrtA * alpha
                Biquad(
                    b0 = (a * ((a + 1.0) - (a - 1.0) * cosw + 2.0 * sqrtA * alpha)) / a0,
                    b1 = (2.0 * a * ((a - 1.0) - (a + 1.0) * cosw)) / a0,
                    b2 = (a * ((a + 1.0) - (a - 1.0) * cosw - 2.0 * sqrtA * alpha)) / a0,
                    a1 = (-2.0 * ((a - 1.0) + (a + 1.0) * cosw)) / a0,
                    a2 = ((a + 1.0) + (a - 1.0) * cosw - 2.0 * sqrtA * alpha) / a0,
                )
            }

            FilterType.HIGH_SHELF -> {
                val a0 = (a + 1.0) - (a - 1.0) * cosw + 2.0 * sqrtA * alpha
                Biquad(
                    b0 = (a * ((a + 1.0) + (a - 1.0) * cosw + 2.0 * sqrtA * alpha)) / a0,
                    b1 = (-2.0 * a * ((a - 1.0) + (a + 1.0) * cosw)) / a0,
                    b2 = (a * ((a + 1.0) + (a - 1.0) * cosw - 2.0 * sqrtA * alpha)) / a0,
                    a1 = (2.0 * ((a - 1.0) - (a + 1.0) * cosw)) / a0,
                    a2 = ((a + 1.0) - (a - 1.0) * cosw - 2.0 * sqrtA * alpha) / a0,
                )
            }
        }
    }
}
