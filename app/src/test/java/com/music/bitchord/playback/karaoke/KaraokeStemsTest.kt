package com.music.bitchord.playback.karaoke

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The store's contract: a sidecar that survives a restart, progress that
 * counts what is on disk, and trimming that takes the oldest first.
 */
class KaraokeStemsTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Before
    fun install() {
        KaraokeStems.install(folder.root)
    }

    private fun writeStem(id: String, frames: Int, store: KaraokeStems.Store = KaraokeStems.Store.Full) {
        val file = KaraokeStems.audio(id, store)!!
        file.writeBytes(ByteArray(frames * 4))
        KaraokeStems.writeMeta(id, KaraokeStem.Meta(44_100, frames.toLong()), store)
    }

    @Test
    fun `the sidecar comes back as it went in`() {
        val meta = KaraokeStem.Meta(44_100, 1_000, complete = true, method = "FULL", from = 250)
        KaraokeStems.writeMeta("song", meta)
        assertEquals(meta, KaraokeStems.meta("song"))
    }

    @Test
    fun `a stem with no sidecar does not exist`() {
        assertNull(KaraokeStems.meta("nothing"))
        assertNull(KaraokeStems.reader("nothing"))
        assertFalse(KaraokeStems.complete("nothing"))
    }

    @Test
    fun `progress counts the frames on disk against the song`() {
        writeStem("song", frames = 400)
        KaraokeStems.writeMeta("song", KaraokeStem.Meta(44_100, 1_000))
        assertEquals(0.4f, KaraokeStems.progressOf("song"), 1e-3f)
        KaraokeStems.writeMeta("song", KaraokeStem.Meta(44_100, 1_000, complete = true))
        assertEquals(1f, KaraokeStems.progressOf("song"), 0f)
    }

    @Test
    fun `a reader opens while the stem is still being written`() {
        writeStem("song", frames = 100)
        val reader = KaraokeStems.reader("song")
        assertNotNull(reader)
        reader!!.close()
    }

    @Test
    fun `trimming takes the least recently used first and keeps the ones asked for`() {
        writeStem("old", frames = 1_000)
        writeStem("older", frames = 1_000)
        writeStem("new", frames = 1_000)
        val files = listOf("old", "older", "new").map { KaraokeStems.audio(it)!! }
        files[0].setLastModified(1_000)
        files[1].setLastModified(2_000)
        files[2].setLastModified(3_000)
        val cap = 2_000L * 4
        KaraokeStems.trim(cap, keep = setOf("new"))
        assertFalse("the oldest should have gone", files[1].exists())
        assertTrue("the one in use must stay", files[2].exists())
    }

    @Test
    fun `clearing removes everything`() {
        writeStem("song", frames = 10)
        assertTrue(KaraokeStems.bytes() > 0)
        KaraokeStems.clear()
        assertEquals(0L, KaraokeStems.bytes())
    }
}
