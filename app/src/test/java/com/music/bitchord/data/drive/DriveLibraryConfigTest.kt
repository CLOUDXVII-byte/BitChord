package com.music.bitchord.data.drive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DriveLibraryConfigTest {

    @Test
    fun `track identity round-trips through the drive prefix`() {
        val id = DriveLibraryConfig.idFor("abc_123")
        assertEquals("drive:abc_123", id)
        assertTrue(DriveLibraryConfig.isDriveId(id))
        assertEquals("abc_123", DriveLibraryConfig.fileIdFromVideoId(id))
    }

    @Test
    fun `non-drive ids are not treated as drive tracks`() {
        assertFalse(DriveLibraryConfig.isDriveId("dQw4w9WgXcQ"))
        assertNull(DriveLibraryConfig.fileIdFromVideoId("dQw4w9WgXcQ"))
    }

    @Test
    fun `stream uri carries the size when it is known`() {
        assertEquals("drive://abc?size=1024", DriveLibraryConfig.streamUri("abc", 1024))
        assertEquals("drive://abc", DriveLibraryConfig.streamUri("abc", 0))
    }

    @Test
    fun `file id is read back from a stream uri`() {
        assertEquals("abc", DriveLibraryConfig.fileIdOf("drive://abc?size=1024"))
        assertEquals("abc", DriveLibraryConfig.fileIdOf("drive://abc"))
        assertNull(DriveLibraryConfig.fileIdOf("https://example.com/abc"))
    }

    @Test
    fun `audio mime types are accepted`() {
        assertTrue(DriveLibraryConfig.isAudioFile("track.flac", "audio/flac"))
        assertTrue(DriveLibraryConfig.isAudioFile("track.m4a", "audio/mp4"))
        assertTrue(DriveLibraryConfig.isAudioFile("track.ogg", "application/ogg"))
    }

    @Test
    fun `extension is used when drive reports octet stream`() {
        assertTrue(DriveLibraryConfig.isAudioFile("track.alac", "application/octet-stream"))
        assertTrue(DriveLibraryConfig.isAudioFile("track.wav", null))
        assertTrue(DriveLibraryConfig.isAudioFile("track.mp3", ""))
    }

    @Test
    fun `folders and unrelated files are not audio`() {
        assertFalse(
            DriveLibraryConfig.isAudioFile("Music", DriveLibraryConfig.FOLDER_MIME),
        )
        assertFalse(DriveLibraryConfig.isAudioFile("cover.jpg", "image/jpeg"))
        assertFalse(DriveLibraryConfig.isAudioFile("notes", null))
    }
}
