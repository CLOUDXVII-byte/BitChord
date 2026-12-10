package com.music.bitchord.playback.audio

import androidx.media3.common.AudioAttributes
import androidx.media3.common.AuxEffectInfo
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.audio.AudioSink
import com.music.bitchord.playback.karaoke.KaraokeProcessor
import com.music.bitchord.playback.karaoke.KaraokeSeparator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executor

/**
 * The sink's half of the karaoke contract: a stage that returns fewer frames
 * than it is given must not stall the renderer, must keep its timestamps on the
 * media timeline, and must not lose the tail at end of stream.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class KaraokeSinkTest {

    /** Records what the sink actually handed over, across calls. */
    private class RecordingSink : AudioSink {
        var configureCount = 0
        var handleBufferCallCount = 0
        var lastHandledBuffer: ByteBuffer? = null
        var lastPresentationTimeUs: Long = C.TIME_UNSET
        var totalBytes = 0L
        var playedToEndOfStream = false
        val timestamps = ArrayList<Long>()
        val framesPerCall = ArrayList<Int>()

        override fun setListener(listener: AudioSink.Listener) {}
        override fun supportsFormat(format: Format): Boolean = true
        override fun getFormatSupport(format: Format): Int = AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
        override fun getCurrentPositionUs(sourceEnded: Boolean): Long = 0L
        override fun configure(audioSinkConfig: AudioSink.AudioSinkConfig) {
            configureCount++
        }

        override fun play() {}
        override fun handleDiscontinuity() {}
        override fun handleBuffer(
            buffer: ByteBuffer,
            presentationTimeUs: Long,
            encodedAccessUnitCount: Int,
        ): Boolean {
            handleBufferCallCount++
            lastHandledBuffer = buffer.duplicate()
            lastPresentationTimeUs = presentationTimeUs
            timestamps += presentationTimeUs
            framesPerCall += buffer.remaining() / (2 * 2)
            totalBytes += buffer.remaining()
            buffer.position(buffer.limit())
            return true
        }

        override fun playToEndOfStream() {
            playedToEndOfStream = true
        }

        override fun isEnded(): Boolean = false
        override fun hasPendingData(): Boolean = false
        override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {}
        override fun getPlaybackParameters(): PlaybackParameters = PlaybackParameters.DEFAULT
        override fun setSkipSilenceEnabled(skipSilenceEnabled: Boolean) {}
        override fun getSkipSilenceEnabled(): Boolean = false
        override fun setAudioAttributes(audioAttributes: AudioAttributes) {}
        override fun getAudioAttributes(): AudioAttributes? = null
        override fun setAudioSessionId(audioSessionId: Int) {}
        override fun setAuxEffectInfo(auxEffectInfo: AuxEffectInfo) {}
        override fun getAudioTrackBufferSizeUs(): Long = 0L
        override fun enableTunnelingV21() {}
        override fun disableTunneling() {}
        override fun setVolume(volume: Float) {}
        override fun pause() {}
        override fun flush() {}
        override fun reset() {}
        override fun release() {}
    }

    private class SilentSeparator(
        override val windowFrames: Int,
        override val overlapFrames: Int,
    ) : KaraokeSeparator {
        override fun separate(interleaved: FloatArray, frames: Int): FloatArray =
            FloatArray(frames * 2)

        override fun close() {}
    }

    private fun configuredSink(karaoke: KaraokeProcessor, delegate: RecordingSink): PrecisionAudioSink {
        val sink = PrecisionAudioSink(
            delegate = delegate,
            dspChain = DspChain(karaoke = karaoke),
            enableFloatOutput = false,
        )
        val format = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_RAW)
            .setPcmEncoding(C.ENCODING_PCM_16BIT)
            .setChannelCount(2)
            .setSampleRate(SAMPLE_RATE)
            .build()
        sink.configure(AudioSink.AudioSinkConfig.Builder(format).build())
        return sink
    }

    private fun blockBytes(frames: Int, value: Short): ByteBuffer {
        val buffer = ByteBuffer.allocate(frames * 2 * 2).order(ByteOrder.nativeOrder())
        repeat(frames * 2) { buffer.putShort(value) }
        buffer.flip()
        return buffer
    }

    private fun processor(): KaraokeProcessor =
        KaraokeProcessor(executor = Executor { it.run() }).apply {
            attach(SilentSeparator(WINDOW, OVERLAP))
            vocalGain = 0f
            enabled = true
        }

    @Test
    fun `the sink accepts empty blocks while a window separates`() {
        val delegate = RecordingSink()
        val sink = configuredSink(processor(), delegate)

        repeat(3) { index ->
            val buffer = blockBytes(BLOCK, 1000)
            assertTrue("block $index was refused", sink.handleBuffer(buffer, index * BLOCK_US, 0))
            assertEquals("no output expected yet", 0, delegate.handleBufferCallCount)
        }
        val fourth = blockBytes(BLOCK, 1000)
        assertTrue(sink.handleBuffer(fourth, 3 * BLOCK_US, 0))
        assertEquals(1, delegate.handleBufferCallCount)
    }

    @Test
    fun `emitted frames carry the media timeline`() {
        val delegate = RecordingSink()
        val sink = configuredSink(processor(), delegate)
        repeat(8) { index ->
            assertTrue(sink.handleBuffer(blockBytes(BLOCK, 1000), index * BLOCK_US, 0))
        }

        assertEquals(5, delegate.timestamps.size)
        assertEquals("the first separated block belongs at the start", 0L, delegate.timestamps.first())
        var emitted = 0L
        delegate.timestamps.forEachIndexed { index, stamp ->
            assertEquals(
                "timestamp $index",
                Util.sampleCountToDurationUs(emitted, SAMPLE_RATE),
                stamp,
            )
            emitted += delegate.framesPerCall[index]
        }
        assertEquals("every separated frame accounted for", 4608L, emitted)
    }

    @Test
    fun `end of stream flushes the held tail`() {
        val delegate = RecordingSink()
        val sink = configuredSink(processor(), delegate)
        repeat(8) { index -> sink.handleBuffer(blockBytes(BLOCK, 1000), index * BLOCK_US, 0) }

        sink.playToEndOfStream()

        assertTrue(delegate.playedToEndOfStream)
        // Eight blocks in, two windows were separated: 2 * (WINDOW - OVERLAP)
        // frames, plus the OVERLAP the second one was still holding back.
        val expectedFrames = 2L * (WINDOW - OVERLAP) + OVERLAP
        assertEquals(expectedFrames * 2 * 2, delegate.totalBytes)
    }

    @Test
    fun `the separated signal is what reaches the delegate`() {
        val delegate = RecordingSink()
        val sink = configuredSink(processor(), delegate)
        repeat(4) { index -> sink.handleBuffer(blockBytes(BLOCK, 1000), index * BLOCK_US, 0) }

        val handed = delegate.lastHandledBuffer!!.duplicate().order(ByteOrder.nativeOrder())
        assertTrue(handed.hasRemaining())
        while (handed.hasRemaining()) {
            assertEquals(0, handed.short.toInt())
        }
    }

    private companion object {
        const val SAMPLE_RATE = 48_000
        const val BLOCK = 1024
        const val BLOCK_US = 21_333L
        const val WINDOW = 4096
        const val OVERLAP = 512
    }
}
