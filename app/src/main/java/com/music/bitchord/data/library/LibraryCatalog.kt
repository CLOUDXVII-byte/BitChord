package com.music.bitchord.data.library

import android.content.Context
import com.music.bitchord.data.LocalMediaRepository
import com.music.bitchord.data.drive.DriveLibrary
import com.music.bitchord.data.listentogether.ListenTogether
import com.music.bitchord.data.matchesSearch
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.smb.SmbRepository
import com.music.bitchord.data.sources.StreamFormat
import com.music.bitchord.data.sources.TrackMatcher
import com.music.bitchord.data.webdav.WebDavRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

/**
 * The listener's own files, across every library BitChord can browse, as one
 * searchable catalogue.
 *
 * These libraries are deliberately not [com.music.bitchord.data.sources.MusicSource]s:
 * they are folder trees, not catalogues with a search endpoint, and turning
 * each into a source would mean a network request on every query. Instead this
 * keeps the last known snapshot and lets [Song.toMediaItem] ask one synchronous
 * question at queue-build time: "is there a better local copy of this track?"
 *
 * A match only wins when the local file is lossless or states at least 320
 * kbps. A local MP3 whose bitrate is not stated is not assumed to beat
 * YouTube's stream; a FLAC, ALAC, WAV or DSD file is genuinely the better copy,
 * and that is the case this exists for.
 */
object LibraryCatalog {

    data class Entry(val song: Song, val format: StreamFormat)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val loadMutex = Mutex()

    private val _entries = MutableStateFlow<List<Entry>>(emptyList())
    val entries: StateFlow<List<Entry>> = _entries.asStateFlow()

    /** Loads the snapshot in the background; safe to call repeatedly. */
    fun init(context: Context) {
        val app = context.applicationContext
        scope.launch { load(app) }
    }

    fun refresh(context: Context) {
        val app = context.applicationContext
        scope.launch { load(app) }
    }

    /** Re-reads every configured library and returns the songs now available. */
    suspend fun refreshNow(context: Context): List<Song> {
        load(context.applicationContext)
        return songs()
    }

    fun songs(): List<Song> = _entries.value.map { it.song }

    fun search(query: String): List<Song> = songs().filter { it.matchesSearch(query) }

    /**
     * A lossless local copy of [song], when the listener asked for local
     * preference and is not in a party that has been pinned to YouTube.
     */
    fun preferredCopy(song: Song): Song? {
        if (song.isVideo || song.localUri != null) return null
        if (song.videoId.startsWith("webdav:") || song.videoId.startsWith("smb:") ||
            song.videoId.startsWith("drive:")
        ) {
            return null
        }
        return preferredEntryFor(TrackMatcher.targetOf(song), song.videoId)?.song
    }

    /**
     * The best lossless or high-bitrate copy of [target], or null when the
     * listener has not asked for one or the catalogue has no match.
     *
     * Resolver callers use this too: a queue item built before the catalogue
     * finished loading still gets the local copy when it starts playing.
     */
    fun preferredEntryFor(target: TrackMatcher.Target, excludeVideoId: String? = null): Entry? {
        if (!AppSettings.preferLocalLibrary.value) return null
        if (target.isVideo || target.title.isBlank()) return null
        if (AppSettings.partyForceYouTube.value && ListenTogether.state.value.inParty) return null
        val candidates = _entries.value
            .filter {
                it.song.localUri != null &&
                    it.song.videoId != excludeVideoId &&
                    (it.format.isLossless == true || (it.format.kbps ?: 0) >= 320)
            }
            .map { it.song }
        val match = TrackMatcher.best(candidates, target)
            ?: relaxedMatch(candidates, target)
            ?: return null
        if (match.localUri == null || match.videoId == excludeVideoId) return null
        return _entries.value.firstOrNull { it.song.videoId == match.videoId }
    }

    /**
     * A file whose tags name a different or missing artist is still the same
     * recording when its title and runtime agree. Local rips frequently carry
     * "Unknown Artist" or a compilation credit, so the strict matcher refuses
     * a copy the listener plainly owns. Only an exact title/version match with
     * a runtime within two seconds is allowed through here.
     */
    private fun relaxedMatch(candidates: List<Song>, target: TrackMatcher.Target): Song? {
        val wantedSeconds = target.durationSec ?: return null
        val close = candidates.filter { candidate ->
            val seconds = TrackMatcher.secondsOf(candidate.durationText) ?: return@filter false
            kotlin.math.abs(seconds - wantedSeconds) <= RELAXED_DURATION_SEC
        }
        if (close.isEmpty()) return null
        val relaxed = target.copy(artist = "", album = null, isExplicit = null)
        return TrackMatcher.best(close, relaxed)
    }

    private suspend fun load(context: Context) = loadMutex.withLock {
        val local = if (LocalMediaRepository.hasStoragePermission(context)) {
            runCatching { LocalMediaRepository.getLocalMusic(context) }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        val drive = DriveLibrary.tracks.value
        val webDav = if (WebDavRepository.isConfigured()) {
            withTimeoutOrNull(SOURCE_TIMEOUT_MS) {
                runCatching { WebDavRepository.getSongs() }.getOrDefault(emptyList())
            } ?: emptyList()
        } else {
            emptyList()
        }
        val smb = if (SmbRepository.isConfigured()) {
            withTimeoutOrNull(SOURCE_TIMEOUT_MS) {
                runCatching { SmbRepository.getSongs() }.getOrDefault(emptyList())
            } ?: emptyList()
        } else {
            emptyList()
        }
        _entries.value = (local + drive + webDav + smb)
            .filter { it.localUri != null }
            .distinctBy { it.videoId }
            .map { Entry(it, formatOf(it)) }
    }

    private fun formatOf(song: Song): StreamFormat {
        val hint = song.downloadFormat
            ?: song.localPath
            ?: song.localUri
            ?: song.title
        val codec = hint
            .substringBefore('?')
            .substringAfterLast('/')
            .substringAfterLast('.')
            .lowercase(Locale.ROOT)
            .takeIf { it.length in 2..5 }
        val kbps = Regex("""(\d{2,3})\s*kbps""", RegexOption.IGNORE_CASE)
            .find(hint)
            ?.groupValues
            ?.get(1)
            ?.toIntOrNull()
        return StreamFormat(codec = codec, kbps = kbps)
    }

    private const val SOURCE_TIMEOUT_MS = 10_000L
    private const val RELAXED_DURATION_SEC = 2
}
