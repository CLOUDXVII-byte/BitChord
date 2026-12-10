package com.music.bitchord.playback.karaoke

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The vocals file's contract: what is on disk is what comes back, what is not
 * is silence, and a song separated in two parts reads as one.
 */
class KaraokeStemTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun pcm(vararg frames: Float): File {
        val file = folder.newFile()
        val bytes = ByteArray(frames.size * 2)
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        for (value in frames) {
            val sample = (value * 32767f).toInt()
            buffer.putShort(sample.toShort())
        }
        file.writeBytes(bytes)
        return file
    }

    @Test
    fun `frames come back where they were written`() {
        val file = pcm(0.5f, -0.5f, 0.25f, 0.25f, 0f, 0f, 0.75f, 0.75f)
        val stem = KaraokeStem.open(file, null, KaraokeStem.Meta(44_100, 4))!!
        val out = FloatArray(4 * 2)
        assertEquals(4, stem.read(0, 4, out))
        assertEquals(0.5f, out[0], 1e-3f)
        assertEquals(-0.5f, out[1], 1e-3f)
        assertEquals(0.75f, out[6], 1e-3f)
        stem.close()
    }

    @Test
    fun `frames past what was written are silence and are not counted`() {
        val file = pcm(0.5f, 0.5f, 0.5f, 0.5f)
        val stem = KaraokeStem.open(file, null, KaraokeStem.Meta(44_100, 100))!!
        val out = FloatArray(10 * 2) { 9f }
        assertEquals(2, stem.read(0, 10, out))
        assertEquals(0.5f, out[0], 1e-3f)
        assertEquals(0f, out[4], 0f)
        assertEquals(0f, out[18], 0f)
        stem.close()
    }

    @Test
    fun `a song separated in two parts reads as one`() {
        // Frames 0..1 in the main file, 2..3 in the part that starts at frame 2.
        val main = pcm(0.1f, 0.1f, 0.2f, 0.2f)
        val part = pcm(0.3f, 0.3f, 0.4f, 0.4f)
        val stem = KaraokeStem.open(main, part, KaraokeStem.Meta(44_100, 4, from = 2))!!
        val out = FloatArray(4 * 2)
        assertEquals(4, stem.read(0, 4, out))
        assertEquals(0.1f, out[0], 1e-3f)
        assertEquals(0.2f, out[2], 1e-3f)
        assertEquals(0.3f, out[4], 1e-3f)
        assertEquals(0.4f, out[6], 1e-3f)
        stem.close()
    }

    @Test
    fun `reading past the end of the song stops at the song`() {
        val file = pcm(0.5f, 0.5f)
        val stem = KaraokeStem.open(file, null, KaraokeStem.Meta(44_100, 1))!!
        val out = FloatArray(8 * 2)
        assertEquals(1, stem.read(0, 8, out))
        stem.close()
    }
}
