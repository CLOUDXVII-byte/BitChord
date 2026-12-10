package com.music.bitchord.playback.karaoke

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * The separation driver's transforms, checked without a model.
 *
 * With the mask held at one the driver is a delay line: what goes in must come
 * out, sample for sample. That is the only way to test the windowing, the
 * overlap-add and the chunk boundaries without a network, and it is exactly the
 * test Prism runs for the same reason.
 */
class SpleeterTest {

    private val rate = Spleeter.RATE

    private fun signal(frames: Int): FloatArray {
        val out = FloatArray(frames * 2)
        for (frame in 0 until frames) {
            val value = (0.4 * sin(2.0 * PI * 440.0 * frame / rate)).toFloat() +
                (0.2 * sin(2.0 * PI * 3_000.0 * frame / rate)).toFloat()
            out[frame * 2] = value
            out[frame * 2 + 1] = value
        }
        return out
    }

    @Test
    fun `with the mask held at one the song comes back as it went in`() {
        val frames = Spleeter.FRAMES * Spleeter.HOP + Spleeter.HOP * 8
        val input = signal(frames)
        val spleeter = Spleeter(separate = false)
        val blocks = ArrayList<FloatArray>()
        var fed = 0
        val step = 4096
        while (fed < frames) {
            val take = minOf(step, frames - fed)
            spleeter.feed(input.copyOfRange(fed * 2, (fed + take) * 2), take)
            blocks += spleeter.drain()
            fed += take
        }
        blocks += spleeter.finish()
        val output = blocks.fold(FloatArray(0)) { all, piece -> all + piece }

        assertEquals("the song's length must not change", frames, output.size / 2)
        // The first and last window are half-covered by construction, so the
        // comparison starts a window in and stops a window short.
        var worst = 0f
        for (frame in Spleeter.N_FFT until frames - Spleeter.N_FFT) {
            worst = maxOf(worst, abs(output[frame * 2] - input[frame * 2]))
        }
        assertTrue("the transforms must be transparent, worst error was $worst", worst < 2e-3f)
    }

    @Test
    fun `the quick way takes the middle out and leaves the sides`() {
        // 500 Hz centred (what a lead vocal looks like) and 2 kHz on the left
        // only (what a guitar on one side looks like). Both in the voice's band.
        val frames = Spleeter.FRAMES * Spleeter.HOP
        val input = FloatArray(frames * 2)
        for (frame in 0 until frames) {
            val centre = (0.3 * sin(2.0 * PI * 500.0 * frame / rate)).toFloat()
            val side = (0.3 * sin(2.0 * PI * 2_000.0 * frame / rate)).toFloat()
            input[frame * 2] = centre + side
            input[frame * 2 + 1] = centre
        }
        val spleeter = Spleeter()
        spleeter.feed(input, frames)
        val vocals = spleeter.finish()
        assertEquals(KaraokeSeparation.Quick, spleeter.ran)

        // The vocals are what was taken out: the middle, not the sides.
        val middle = energy(vocals, 500.0)
        val sides = energy(vocals, 2_000.0)
        assertTrue("the centred voice must come out, energy was $middle", middle > 0.05)
        assertTrue("the side-panned part must stay, energy was $sides", sides < middle / 20)
    }

    /** Rough energy at [hz] over both channels, by a single-bin DFT. */
    private fun energy(samples: FloatArray, hz: Double): Double {
        var re = 0.0
        var im = 0.0
        val frames = samples.size / 2
        val from = Spleeter.N_FFT
        val to = frames - Spleeter.N_FFT
        for (frame in from until to) {
            val phase = 2.0 * PI * hz * frame / rate
            val value = (samples[frame * 2] + samples[frame * 2 + 1]).toDouble()
            re += value * kotlin.math.cos(phase)
            im += value * sin(phase)
        }
        val n = (to - from).toDouble().coerceAtLeast(1.0)
        return kotlin.math.sqrt(re * re + im * im) / n
    }
}
