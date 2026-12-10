package com.music.bitchord.playback.karaoke

import com.music.bitchord.playback.audio.AudioBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The karaoke stage's contract, checked on the samples it produces.
 *
 * The stage is a filter, so the things that matter are: the frames it is handed
 * come back (never fewer, never more), a centred tone in the vocal's range is
 * what disappears, everything else is left where it was, and switching it on or
 * off is a fade rather than a click.
 */
class KaraokeProcessorTest {

    private fun processor(gain: Float = 0f, channels: Int = 2): KaraokeProcessor =
        KaraokeProcessor().apply {
            configure(SAMPLE_RATE, channels)
            vocalGain = gain
            enabled = true
        }

    /** One generator for both channels, called once per frame. */
    private fun block(frames: Int, value: (Int) -> Float): AudioBlock {
        val block = AudioBlock(channelCount = 2, capacityFrames = frames)
        for (frame in 0 until frames) {
            val sample = value(frame)
            block.samples[frame * 2] = sample
            block.samples[frame * 2 + 1] = sample
        }
        block.setFrameCount(frames)
        return block
    }

    private fun block(frames: Int, left: (Int) -> Float, right: (Int) -> Float): AudioBlock {
        val block = AudioBlock(channelCount = 2, capacityFrames = frames)
        for (frame in 0 until frames) {
            block.samples[frame * 2] = left(frame)
            block.samples[frame * 2 + 1] = right(frame)
        }
        block.setFrameCount(frames)
        return block
    }

    /**
     * Runs [seconds] of a tone through in sink-sized blocks and returns the
     * second half of what came out, by which point the stage has settled.
     */
    private fun KaraokeProcessor.runTone(
        hz: Double,
        seconds: Double,
        amplitude: Float = 0.5f,
    ): FloatArray {
        val total = (SAMPLE_RATE * seconds).toInt()
        val collected = ArrayList<Float>(total)
        var phase = 0
        while (phase < total) {
            val frames = minOf(4096, total - phase)
            val block = block(frames) {
                (amplitude * sin(2.0 * PI * hz * (phase + it) / SAMPLE_RATE)).toFloat()
            }
            process(block)
            for (frame in 0 until frames) collected.add(block.samples[frame * 2])
            phase += frames
        }
        val from = collected.size / 2
        return FloatArray(collected.size - from) { collected[from + it] }
    }

    private fun rms(values: FloatArray): Double {
        if (values.isEmpty()) return 0.0
        var sum = 0.0
        for (value in values) sum += value.toDouble() * value
        return sqrt(sum / values.size)
    }

    @Test
    fun `off leaves the block untouched`() {
        val processor = KaraokeProcessor().apply { configure(SAMPLE_RATE, 2) }
        val input = block(512) { 0.25f }
        processor.process(input)
        assertEquals(512, input.frameCount)
        assertEquals(0.25f, input.samples[0], 0f)
        assertEquals(0.25f, input.samples[1023], 0f)
    }

    @Test
    fun `a mono stream is left alone even when on`() {
        val processor = KaraokeProcessor().apply {
            configure(SAMPLE_RATE, 1)
            enabled = true
            vocalGain = 0f
        }
        val input = block(512) { -0.5f }
        processor.process(input)
        assertEquals(-0.5f, input.samples[7], 0f)
    }

    @Test
    fun `the frame count never changes`() {
        val processor = processor()
        for (frames in intArrayOf(1, 17, 256, 1024, 4096)) {
            val input = block(frames) { 0.1f }
            processor.process(input)
            assertEquals("a filter must not change how much audio there is", frames, input.frameCount)
        }
    }

    @Test
    fun `a centred tone in the vocal band is cancelled`() {
        val processor = processor(gain = 0f)
        val tail = processor.runTone(hz = 1_000.0, seconds = 1.0)
        val ratio = rms(tail) / (0.5 / sqrt(2.0))
        assertTrue("the vocal band should be gone, left $ratio of it", ratio < 0.05)
    }

    @Test
    fun `a centred bass tone survives`() {
        val processor = processor(gain = 0f)
        val tail = processor.runTone(hz = 60.0, seconds = 1.0)
        val ratio = rms(tail) / (0.5 / sqrt(2.0))
        assertTrue("the bass must stay, only $ratio of it left", ratio > 0.8)
    }

    @Test
    fun `side content passes through untouched`() {
        // Left and right are opposites, so there is nothing in the middle to
        // take out. The stage's own delay still applies, so the comparison is
        // against the input that many frames earlier.
        val processor = processor(gain = 0f)
        val tone: (Int) -> Float = { (0.4 * sin(2.0 * PI * 1_000.0 * it / SAMPLE_RATE)).toFloat() }
        val frames = 4096
        // Past the crossfade from dry to filtered.
        repeat(12) { processor.process(block(4096, tone, { -tone(it) })) }
        val input = block(frames, tone, { -tone(it) })
        val original = input.samples.copyOf()
        processor.process(input)
        val delay = processor.latencyFrames
        for (frame in delay until frames) {
            for (channel in 0 until 2) {
                val index = frame * 2 + channel
                assertEquals(
                    "side channel changed at $index",
                    original[(frame - delay) * 2 + channel],
                    input.samples[index],
                    1e-6f,
                )
            }
        }
    }

    @Test
    fun `gain one leaves the mix alone`() {
        val processor = processor(gain = 1f)
        val frames = 4096
        val input = block(frames) { (0.4 * sin(2.0 * PI * 1_000.0 * it / SAMPLE_RATE)).toFloat() }
        val original = input.samples.copyOf()
        processor.process(input)
        // Nothing is being taken out, so there is nothing to line up: the mix
        // comes back as it went in, with no delay at all.
        for (frame in 0 until frames) {
            assertEquals(original[frame * 2], input.samples[frame * 2], 1e-6f)
        }
    }

    @Test
    fun `switching on fades rather than steps`() {
        val processor = KaraokeProcessor().apply { configure(SAMPLE_RATE, 2) }
        processor.vocalGain = 0f
        var phase = 0
        val tone: () -> Float = {
            val value = (0.5 * sin(2.0 * PI * 1_000.0 * phase / SAMPLE_RATE)).toFloat()
            phase++
            value
        }
        // A continuous tone, played with karaoke off and then switched on.
        val before = block(2048) { tone() }
        processor.process(before)
        processor.enabled = true
        val after = block(2048) { tone() }
        processor.process(after)

        var biggest = 0f
        var previous = before.samples[(2048 - 1) * 2]
        for (frame in 0 until 2048) {
            val now = after.samples[frame * 2]
            biggest = maxOf(biggest, abs(now - previous))
            previous = now
        }
        // The tone's own steepest step is 2*pi*f/sr * amplitude; a click is
        // far larger than that.
        val ownStep = (2.0 * PI * 1_000.0 / SAMPLE_RATE * 0.5).toFloat()
        assertTrue("a switch must not click, biggest step $biggest", biggest < ownStep * 1.5f)
    }

    @Test
    fun `flush clears the filter's memory`() {
        val processor = processor(gain = 0f)
        processor.runTone(hz = 1_000.0, seconds = 0.2)
        processor.flush()
        val silence = block(256) { 0f }
        processor.process(silence)
        for (index in 0 until 512) {
            assertEquals("the old position must not ring on", 0f, silence.samples[index], 1e-7f)
        }
    }

    private companion object {
        const val SAMPLE_RATE = 44_100
    }
}
