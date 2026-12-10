package com.music.bitchord.playback.karaoke

import com.music.bitchord.playback.audio.AudioBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sin

/**
 * The playback stage's contract, on numbers rather than flags.
 *
 * The song here is two tones: a 300 Hz "voice" and a 1 kHz "band". The stem is
 * the 300 Hz one, so a working stage leaves the 1 kHz tone and nothing else, and
 * the difference from it is the error the listener would hear.
 */
class KaraokeProcessorTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val rate = 44_100

    /**
     * Aperiodic on purpose: a pure tone correlates with itself equally well at
     * every period, so a tone would let the aligner lock on to an alias and the
     * test would be measuring nothing.
     */
    private fun voice(frame: Int): Float {
        var hash = frame * -1640531535 + 1013904223
        hash = hash xor (hash ushr 16)
        hash *= 0x7feb352d
        hash = hash xor (hash ushr 15)
        return ((hash and 0xFFFF) / 65535f - 0.5f) * 0.6f
    }

    private fun band(frame: Int) = (0.4 * sin(2.0 * PI * 1_000.0 * frame / rate)).toFloat()

    private fun mix(frame: Int) = voice(frame) + band(frame)

    /** A vocals stem, delayed by [shift] frames relative to the mix it was made from. */
    private fun stemFile(frames: Int, shift: Int = 0): Pair<File, KaraokeStem.Meta> {
        val file = folder.newFile()
        val bytes = ByteArray(frames * 4)
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        for (frame in 0 until frames) {
            val value = voice(frame - shift)
            buffer.putShort((value * 32767f).toInt().toShort())
            buffer.putShort((value * 32767f).toInt().toShort())
        }
        file.writeBytes(bytes)
        return file to KaraokeStem.Meta(rate, frames.toLong())
    }

    private fun source(file: File, meta: KaraokeStem.Meta) = KaraokeProcessor.StemSource { _, _ ->
        KaraokeStem.open(file, null, meta)
    }

    private fun block(startFrame: Int, frames: Int): AudioBlock {
        val block = AudioBlock(channelCount = 2, capacityFrames = frames)
        for (frame in 0 until frames) {
            val value = mix(startFrame + frame)
            block.samples[frame * 2] = value
            block.samples[frame * 2 + 1] = value
        }
        block.setFrameCount(frames)
        return block
    }

    private fun KaraokeProcessor.play(
        from: Int,
        until: Int,
        frames: Int = 1024,
        onBlock: (AudioBlock, Int) -> Unit = { _, _ -> },
    ) {
        var frame = from
        while (frame < until) {
            val block = block(frame, frames)
            setPositionUs(frame * 1_000_000L / rate)
            process(block)
            onBlock(block, frame)
            frame += frames
        }
    }

    @Test
    fun `the voice comes out and the rest of the song stays`() {
        val (file, meta) = stemFile(rate * 4)
        val processor = KaraokeProcessor(source(file, meta))
        processor.configure(rate, 2)
        processor.enabled = true
        processor.vocalGain = 0f
        processor.trackId = "song"

        var aligned: Pair<Float, Long>? = null
        var error = 0f
        processor.play(0, rate * 3) { block, start ->
            if (aligned == null && start >= rate * 2) aligned = processor.alignNow()
            if (start >= rate * 5 / 2) {
                for (frame in 0 until block.frameCount) {
                    error = max(error, abs(block.samples[frame * 2] - band(start + frame)))
                }
            }
        }
        assertNotNull("two seconds of music must be enough to line the vocals up", aligned)
        assertTrue("the output should be the band alone, worst error was $error", error < 0.01f)
    }

    @Test
    fun `a stem that does not line up is not taken out`() {
        // Noise rather than the voice: the correlation cannot lock on.
        val file = folder.newFile()
        val random = java.util.Random(7)
        val bytes = ByteArray(rate * 2 * 4)
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        repeat(rate * 2 * 2) { buffer.putShort((random.nextFloat() * 2f - 1f).times(8000).toInt().toShort()) }
        file.writeBytes(bytes)
        val processor = KaraokeProcessor(source(file, KaraokeStem.Meta(rate, rate * 2L)))
        processor.configure(rate, 2)
        processor.enabled = true
        processor.vocalGain = 0f
        processor.trackId = "song"

        var aligned: Pair<Float, Long>? = null
        var error = 0f
        processor.play(0, rate * 2 + rate / 2) { block, start ->
            if (aligned == null && start >= rate * 2) aligned = processor.alignNow()
            if (start >= rate * 2) {
                for (frame in 0 until block.frameCount) {
                    error = max(error, abs(block.samples[frame * 2] - mix(start + frame)))
                }
            }
        }
        assertTrue("unrelated audio must not be treated as the voice", aligned == null)
        assertTrue("the song must play untouched, worst error was $error", error < 1e-4f)
    }

    @Test
    fun `a stem that is late by ten milliseconds is still lined up`() {
        val shift = rate / 100
        val (file, meta) = stemFile(rate * 4, shift = shift)
        val processor = KaraokeProcessor(source(file, meta))
        processor.configure(rate, 2)
        processor.enabled = true
        processor.vocalGain = 0f
        processor.trackId = "song"

        var aligned: Pair<Float, Long>? = null
        var error = 0f
        processor.play(0, rate * 3) { block, start ->
            if (aligned == null && start >= rate * 2) aligned = processor.alignNow()
            if (start >= rate * 5 / 2) {
                for (frame in 0 until block.frameCount) {
                    error = max(error, abs(block.samples[frame * 2] - band(start + frame)))
                }
            }
        }
        assertNotNull("a ten millisecond offset must still match", aligned)
        assertEquals("the stem must be read ahead by the offset", shift.toLong(), aligned!!.second)
        assertTrue("the offset must be compensated, worst error was $error", error < 0.01f)
    }

    @Test
    fun `level one leaves the song as it is`() {
        val (file, meta) = stemFile(rate * 4)
        val processor = KaraokeProcessor(source(file, meta))
        processor.configure(rate, 2)
        processor.enabled = true
        processor.vocalGain = 1f
        processor.trackId = "song"

        var error = 0f
        processor.play(0, rate * 2 + rate / 2) { block, start ->
            if (start == rate * 2) processor.alignNow()
            if (start >= rate * 2) {
                for (frame in 0 until block.frameCount) {
                    error = max(error, abs(block.samples[frame * 2] - mix(start + frame)))
                }
            }
        }
        assertTrue("level one is the song untouched, worst error was $error", error < 1e-4f)
    }

    @Test
    fun `no stem means the song plays untouched`() {
        val processor = KaraokeProcessor(KaraokeProcessor.StemSource { _, _ -> null })
        processor.configure(rate, 2)
        processor.enabled = true
        processor.vocalGain = 0f
        processor.trackId = "song"

        var error = 0f
        processor.play(0, rate / 2) { block, start ->
            for (frame in 0 until block.frameCount) {
                error = max(error, abs(block.samples[frame * 2] - mix(start + frame)))
            }
        }
        assertTrue("nothing to take out, nothing taken, worst error was $error", error < 1e-4f)
    }
}
