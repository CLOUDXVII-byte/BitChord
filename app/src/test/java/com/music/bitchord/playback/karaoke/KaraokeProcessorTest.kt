package com.music.bitchord.playback.karaoke

import com.music.bitchord.playback.audio.AudioBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The karaoke stage's contract, checked on the numbers rather than on flags.
 *
 * The window here is deliberately tiny (4096 frames, 512 of overlap) so the
 * tests are about the pipeline rather than about four seconds of audio; the
 * arithmetic is the same at any size.
 */
class KaraokeProcessorTest {

    private val direct = Executor { it.run() }

    private class FakeSeparator(
        override val windowFrames: Int,
        override val overlapFrames: Int,
        private val answer: (FloatArray) -> FloatArray?,
    ) : KaraokeSeparator {
        var calls = 0
        override fun separate(interleaved: FloatArray, frames: Int): FloatArray? {
            calls++
            return answer(interleaved)
        }

        override fun close() {}
    }

    private fun processor(
        separator: KaraokeSeparator? = null,
        gain: Float = 1f,
    ): KaraokeProcessor = KaraokeProcessor(executor = direct).apply {
        configure(SAMPLE_RATE, 2)
        attach(separator)
        vocalGain = gain
        enabled = true
    }

    private fun block(frames: Int, value: (Int) -> Float): AudioBlock {
        val block = AudioBlock(channelCount = 2, capacityFrames = frames)
        for (frame in 0 until frames) {
            block.samples[frame * 2] = value(frame)
            block.samples[frame * 2 + 1] = value(frame)
        }
        block.setFrameCount(frames)
        return block
    }

    /** Runs one block through and returns the frames it emitted. */
    private fun KaraokeProcessor.feed(input: AudioBlock): FloatArray {
        process(input)
        return input.samples.copyOf(input.frameCount * 2)
    }

    @Test
    fun `a model slower than the song is measured as such`() {
        val window = 4096
        val slow = FakeSeparator(window, 512) {
            // The window is 4096 frames at 44.1 kHz, about 93 ms of audio.
            Thread.sleep(200)
            it.copyOf()
        }
        val processor = KaraokeProcessor(executor = direct).apply { configure(SAMPLE_RATE, 2) }
        val factor = processor.probe(slow)
        assertTrue("a 200 ms answer for 93 ms of audio must read below real time, got $factor", factor < 1f)
        assertTrue(factor > 0f)
    }

    @Test
    fun `a model faster than the song is measured as such`() {
        val fast = FakeSeparator(4096, 512) { it.copyOf() }
        val processor = KaraokeProcessor(executor = direct).apply { configure(SAMPLE_RATE, 2) }
        val factor = processor.probe(fast)
        assertTrue("an instant answer must read far above real time, got $factor", factor > 1f)
    }

    @Test
    fun `the filter answers every block once the model steps aside`() {
        val processor = processor(separator = FakeSeparator(4096, 512) { it.copyOf() }, gain = 0f)
        processor.setMode(KaraokeProcessor.Mode.Fast)
        assertEquals(false, processor.isActive)
        assertTrue(processor.hasRoom(8192))

        // A centred tone in the vocal band is what the filter takes out, and
        // every block still comes back whole.
        var phase = 0
        var peak = 0f
        repeat(40) {
            val input = block(1024) {
                val value = (0.5 * sin(2.0 * PI * 1_000.0 * phase / SAMPLE_RATE)).toFloat()
                phase++
                value
            }
            processor.process(input)
            assertEquals(1024, input.frameCount)
            if (it > 20) {
                for (frame in 0 until 1024) peak = maxOf(peak, abs(input.samples[frame * 2]))
            }
        }
        assertTrue("the filter must still cancel the vocal band, peak was $peak", peak < 0.05f)
    }

    @Test
    fun `the model is used while it keeps up`() {
        // The fake answers with silence, which is the instrumental with the
        // whole mix as vocal: at gain zero the stage must output nothing.
        val processor = processor(separator = FakeSeparator(4096, 512) { FloatArray(it.size) }, gain = 0f)
        assertEquals(KaraokeProcessor.Mode.Model, processor.mode)
        var loudest = 0f
        repeat(10) {
            val input = block(1024) { 0.4f }
            processor.process(input)
            for (frame in 0 until input.frameCount) loudest = maxOf(loudest, abs(input.samples[frame * 2]))
        }
        assertTrue("the model's answer should have been used, loudest was $loudest", loudest < 1e-6f)
    }

    @Test
    fun `bypass leaves the block untouched`() {
        val processor = KaraokeProcessor(executor = direct).apply { configure(SAMPLE_RATE, 2) }
        val input = block(512) { 0.25f }
        processor.process(input)
        assertEquals(512, input.frameCount)
        assertEquals(0.25f, input.samples[0], 0f)
        assertEquals(0.25f, input.samples[1023], 0f)
    }

    @Test
    fun `an enabled stage with no model still passes through`() {
        val processor = KaraokeProcessor(executor = direct).apply {
            configure(SAMPLE_RATE, 2)
            enabled = true
        }
        val input = block(512) { -0.5f }
        processor.process(input)
        assertEquals(512, input.frameCount)
        assertEquals(-0.5f, input.samples[7], 0f)
    }

    @Test
    fun `nothing is emitted until a full window has arrived`() {
        val separator = FakeSeparator(4096, 512) { it.copyOf() }
        val processor = processor(separator)
        var emitted = 0
        repeat(3) { emitted += processor.feed(block(1024) { 0.1f }).size / 2 }
        assertEquals("three quarters of a window must emit nothing", 0, emitted)
        // The window is separated on the fourth block, and the sink takes at
        // most one block's worth of output per call; the rest stays queued.
        emitted += processor.feed(block(1024) { 0.1f }).size / 2
        assertEquals(1024, emitted)
        assertEquals(1, separator.calls)
    }

    @Test
    fun `gain one returns the mix unchanged`() {
        val separator = FakeSeparator(4096, 512) { it.copyOf() }
        val processor = processor(separator, gain = 1f)
        val output = ArrayList<Float>()
        repeat(8) { output += processor.feed(block(1024) { 0.4f }).toList() }
        assertTrue(output.isNotEmpty())
        output.forEach { assertEquals(0.4f, it, 1e-6f) }
    }

    @Test
    fun `gain zero returns the separated instrumental`() {
        val separator = FakeSeparator(4096, 512) { FloatArray(it.size) }
        val processor = processor(separator, gain = 0f)
        val output = ArrayList<Float>()
        repeat(8) { output += processor.feed(block(1024) { 0.4f }).toList() }
        assertTrue(output.isNotEmpty())
        output.forEach { assertEquals(0f, it, 1e-6f) }
    }

    @Test
    fun `partial gain mixes the vocal back at that level`() {
        val separator = FakeSeparator(4096, 512) { FloatArray(it.size) }
        val processor = processor(separator, gain = 0.25f)
        val output = ArrayList<Float>()
        repeat(8) { output += processor.feed(block(1024) { 0.8f }).toList() }
        assertTrue(output.isNotEmpty())
        // instrumental 0 + (0.8 - 0) * 0.25
        output.forEach { assertEquals(0.2f, it, 1e-6f) }
    }

    @Test
    fun `windows are blended so a constant estimate stays constant`() {
        val separator = FakeSeparator(4096, 512) { FloatArray(it.size) { 0.3f } }
        val processor = processor(separator, gain = 0f)
        val output = ArrayList<Float>()
        repeat(24) { output += processor.feed(block(1024) { 1f }).toList() }
        assertTrue("expected several windows of output", output.size > 4096 * 2)
        output.forEach { assertEquals(0.3f, it, 1e-5f) }
    }

    @Test
    fun `a separator that fails leaves the window audible`() {
        val separator = FakeSeparator(4096, 512) { null }
        val processor = processor(separator, gain = 0f)
        val output = ArrayList<Float>()
        repeat(8) { output += processor.feed(block(1024) { 0.6f }).toList() }
        assertTrue(output.isNotEmpty())
        output.forEach { assertEquals(0.6f, it, 1e-6f) }
    }

    @Test
    fun `flush discards everything buffered`() {
        val separator = FakeSeparator(4096, 512) { it.copyOf() }
        val processor = processor(separator)
        repeat(4) { processor.feed(block(1024) { 0.1f }) }
        processor.flush()
        assertEquals(0, processor.feed(block(1024) { 0.1f }).size)
    }

    @Test
    fun `finish emits the held overlap`() {
        val separator = FakeSeparator(4096, 512) { FloatArray(it.size) { 0.2f } }
        val processor = processor(separator, gain = 0f)
        var emitted = 0
        repeat(4) { emitted += processor.feed(block(1024) { 1f }).size / 2 }
        assertEquals(1024, emitted)
        // Everything still queued comes out, then the held overlap behind it.
        val tail = FloatArray(4096 * 2)
        val drained = processor.drainTail(tail, 4096)
        assertEquals(2560 + 512, drained)
        assertEquals(0.2f, tail[0], 1e-5f)
        assertEquals(0.2f, tail[drained * 2 - 1], 1e-5f)
    }

    @Test
    fun `latency is the overlap only while active`() {
        val separator = FakeSeparator(4096, 512) { it.copyOf() }
        val processor = processor(separator)
        assertEquals(512, processor.latencyFrames)
        processor.enabled = false
        assertEquals(0, processor.latencyFrames)
    }

    @Test
    fun `a stalled separator stops the ring from taking more input`() {
        // A worker that never runs stands in for inference that has fallen
        // behind real time: the input ring fills up and the stage must say so
        // rather than drop frames from its head.
        val queued = ArrayDeque<Runnable>()
        val stalled = KaraokeProcessor(executor = Executor { queued.addLast(it) }).apply {
            configure(SAMPLE_RATE, 2)
            attach(FakeSeparator(4096, 512) { it.copyOf() })
            enabled = true
        }
        var accepted = 0
        while (stalled.hasRoom(1024) && accepted < 100) {
            // A fresh block each round: the stage reports what it emitted by
            // rewriting the block's frame count.
            stalled.process(block(1024) { 0.1f })
            accepted++
        }

        assertTrue("the ring never filled", accepted < 100)
        assertTrue("the ring still claims room", !stalled.hasRoom(1024))
        assertEquals("one window was handed to the worker", 1, queued.size)
    }

    @Test
    fun `a window that never answers holds the renderer rather than the track`() {
        // Inference that does not come back: the sink is told to wait, and
        // nothing is emitted, so the delegate's clock cannot move on without
        // the audio it is waiting for. Handing the block back instead would
        // stamp every later block past the audio it belongs to.
        val gate = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()
        val processor = KaraokeProcessor(executor = worker).apply {
            configure(SAMPLE_RATE, 2)
            attach(
                FakeSeparator(400, 100) {
                    gate.await(5, TimeUnit.SECONDS)
                    null
                },
            )
            enabled = true
        }
        try {
            processor.process(block(400) { 0.5f })
            repeat(10) {
                val after = block(128) { 0.25f }
                processor.process(after)
                assertEquals("nothing may go out while the window is in flight", 0, after.frameCount)
            }
            assertTrue("the stage stays attached", processor.isActive)
        } finally {
            gate.countDown()
            worker.shutdownNow()
        }
    }

    @Test
    fun `the ring stops taking input once it is full and never drops a frame`() {
        val queued = ArrayDeque<Runnable>()
        val waiting = KaraokeProcessor(executor = Executor { queued.addLast(it) }).apply {
            configure(SAMPLE_RATE, 2)
            attach(FakeSeparator(4096, 512) { it.copyOf() })
            enabled = true
        }
        var accepted = 0
        while (waiting.hasRoom(1024) && accepted < 100) {
            waiting.process(block(1024) { 0.1f })
            accepted++
        }
        assertTrue("the ring never filled", accepted < 100)
        assertTrue("a full ring refuses more", !waiting.hasRoom(1024))
        assertEquals("one window was handed to the worker", 1, queued.size)
    }

    private companion object {
        const val SAMPLE_RATE = 44_100
    }
}
