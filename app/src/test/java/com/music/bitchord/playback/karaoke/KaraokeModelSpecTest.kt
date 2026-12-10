package com.music.bitchord.playback.karaoke

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the download button promises: one file, at one size, from one place.
 *
 * The size and hash are what the fetch verifies against, so a typo in either
 * does not fail until a listener has spent 28 MB of mobile data on a file the
 * app then throws away.
 */
class KaraokeModelSpecTest {

    private val model = KaraokeModels.MODEL

    @Test
    fun `the shipped model can be verified`() {
        assertTrue(KaraokeModels.isPinned)
        assertTrue(model.bytes > 0)
        assertEquals(64, model.sha256.length)
        assertTrue(model.sha256.all { it in "0123456789abcdef" })
    }

    @Test
    fun `the model is fetched over https by name`() {
        assertTrue(model.url.startsWith("https://"))
        assertTrue(model.fileName.endsWith(".onnx"))
        assertTrue(model.url.endsWith("/${model.fileName}"))
    }
}
