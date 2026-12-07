package com.music.bitchord.data.drive

import java.util.Locale

/**
 * How a Google Drive music library is addressed and which files belong in it.
 *
 * A Drive track is a file id, not a URL: the media URL carries an access token
 * in a header, and the token is replaced hourly. Keeping the id as the track's
 * identity gives the player a stable address — stable enough for the disk
 * cache, a saved queue entry and a like — while [mediaUrl] is rebuilt per
 * request from whatever token is current.
 */
object DriveLibraryConfig {

    /** The `local:` page the indexed library opens as. */
    const val BROWSE_ID = "local:drive"

    /** Scheme ExoPlayer's chain routes to the authenticated Drive data source. */
    const val SCHEME = "drive"

    /** Prefix for a track's `videoId`, kept apart from YouTube and other sources. */
    const val ID_PREFIX = "drive:"

    const val FOLDER_MIME = "application/vnd.google-apps.folder"

    private const val API = "https://www.googleapis.com/drive/v3"

    /**
     * MIME types Drive reports for the containers BitChord plays. Drive often
     * stores an uploaded file as `application/octet-stream` — particularly
     * from a desktop client that did not sniff it — so [isAudioFile] also
     * checks the extension rather than trusting the MIME alone.
     */
    val audioMimeTypes: Set<String> = setOf(
        "audio/flac",
        "audio/x-flac",
        "audio/alac",
        "audio/x-alac",
        "audio/wav",
        "audio/x-wav",
        "audio/wave",
        "audio/vnd.wave",
        "audio/mpeg",
        "audio/mp3",
        "audio/mpeg3",
        "audio/mp4",
        "audio/x-m4a",
        "audio/m4a",
        "audio/ogg",
        "audio/x-ogg",
        "application/ogg",
        "audio/vorbis",
        "audio/opus",
        "audio/x-opus",
        "audio/aac",
        "audio/x-aac",
        "audio/x-ms-wma",
        "audio/x-aiff",
    )

    val audioExtensions: Set<String> = setOf(
        "flac", "alac", "wav", "mp3", "m4a", "m4b", "ogg", "oga", "opus", "aac", "aif", "aiff", "wma",
    )

    fun isAudioFile(name: String, mimeType: String?): Boolean {
        val mime = mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
        if (mime != null && mime in audioMimeTypes) return true
        val extension = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return extension in audioExtensions
    }

    /** The track id stored on a [com.music.bitchord.data.model.Song]. */
    fun idFor(fileId: String): String = ID_PREFIX + fileId

    fun isDriveId(videoId: String): Boolean = videoId.startsWith(ID_PREFIX)

    fun fileIdFromVideoId(videoId: String): String? =
        videoId.removePrefix(ID_PREFIX).takeIf { isDriveId(videoId) && it.isNotBlank() }

    /**
     * The `drive://` address the player opens. The size rides along because
     * the data source must report a determinate length before reading a byte,
     * and asking Drive for it on every open would be a round trip before the
     * first range.
     */
    fun streamUri(fileId: String, sizeBytes: Long): String =
        if (sizeBytes > 0) "$SCHEME://$fileId?size=$sizeBytes" else "$SCHEME://$fileId"

    /** The file id in a `drive://` URI, or null when [uri] is not one. */
    fun fileIdOf(uri: String): String? {
        val prefix = "$SCHEME://"
        if (!uri.startsWith(prefix)) return null
        return uri.substring(prefix.length)
            .substringBefore('?')
            .substringBefore('/')
            .takeIf { it.isNotBlank() }
    }

    /** The REST endpoint that serves the file's bytes, for ranged reads. */
    fun mediaUrl(fileId: String): String = "$API/files/$fileId?alt=media&supportsAllDrives=true"
}
