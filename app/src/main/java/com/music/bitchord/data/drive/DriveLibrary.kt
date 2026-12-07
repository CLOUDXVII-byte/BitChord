package com.music.bitchord.data.drive

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.media.MediaMetadataRetriever
import androidx.core.content.edit
import com.music.bitchord.R
import com.music.bitchord.data.LocalMediaRepository
import com.music.bitchord.data.backup.DriveAuth
import com.music.bitchord.data.library.LibraryCatalog
import com.music.bitchord.data.model.PlaybackSourceType
import com.music.bitchord.data.model.Song
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * The listener's Google Drive music library: which account and folders they
 * chose, the tracks indexed out of them, and the token both indexing and
 * playback read.
 *
 * Deliberately separate from [com.music.bitchord.data.backup.DriveBackup].
 * Backup writes to a hidden `drive.appdata` folder; the library reads the
 * listener's own Drive under `drive.readonly`. Each can be connected on its
 * own, and disconnecting one leaves the other alone.
 */
object DriveLibrary {

    private const val PREFS = "bitchord_drive_library"
    private const val KEY_ACCOUNT = "account"
    private const val KEY_ACCOUNT_NAME = "account_name"
    private const val KEY_FOLDERS = "folders"
    private const val KEY_SUBFOLDERS = "include_subfolders"
    private const val KEY_NEEDS_SIGN_IN = "needs_sign_in"
    private const val KEY_LAST_SCAN = "last_scan"
    private const val KEY_LAST_ERROR = "last_error"
    private const val TRACKS_FILE = "drive_library.json"
    private const val ART_DIR = "drive_art"

    /** Google's access tokens last an hour; refresh well before that. */
    private const val TOKEN_LIFETIME_MS = 45 * 60 * 1000L

    data class Folder(val id: String, val name: String)

    data class Settings(
        val account: String? = null,
        val accountName: String? = null,
        val folders: List<Folder> = emptyList(),
        val includeSubfolders: Boolean = true,
        val needsSignIn: Boolean = false,
        val lastScanAt: Long = 0L,
        val lastError: String? = null,
    ) {
        val connected: Boolean get() = account != null
        val displayName: String get() = accountName ?: account.orEmpty()
    }

    sealed interface Scan {
        data object Idle : Scan
        data class Listing(val folders: Int, val tracks: Int) : Scan
        data class Reading(val done: Int, val total: Int) : Scan
        data class Done(val tracks: Int) : Scan
        data class Failed(val message: String, val needsSignIn: Boolean = false) : Scan
    }

    class NeedsSignIn : Exception("Sign in to Google Drive again")

    private val _settings = MutableStateFlow(Settings())
    val settings: StateFlow<Settings> = _settings.asStateFlow()

    private val _tracks = MutableStateFlow<List<Song>>(emptyList())
    val tracks: StateFlow<List<Song>> = _tracks.asStateFlow()

    private val _scan = MutableStateFlow<Scan>(Scan.Idle)
    val scan: StateFlow<Scan> = _scan.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tokenMutex = Mutex()

    @Volatile private var cachedToken: String? = null
    @Volatile private var cachedAt = 0L

    private lateinit var app: Application
    private lateinit var prefs: SharedPreferences
    private var scanJob: Job? = null

    fun init(application: Application) {
        app = application
        prefs = application.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        _settings.value = readSettings()
        _tracks.value = if (_settings.value.connected) readTracks(application) else emptyList()
    }

    suspend fun beginSignIn(context: Context): DriveAuth.Outcome =
        DriveAuth.authorize(context, _settings.value.account, setOf(DriveAuth.SCOPE_READONLY))

    suspend fun finishSignIn(context: Context, data: Intent?): DriveAuth.Outcome {
        val outcome = DriveAuth.fromIntent(context, data)
        if (outcome is DriveAuth.Outcome.Granted) adopt(context, outcome.accessToken)
        return outcome
    }

    /** Keeps the token from a sign-in that just completed and records the account. */
    suspend fun adopt(context: Context, token: String) {
        val profile = withContext(Dispatchers.IO) { DriveLibraryClient.profile(token) }
        val email = profile.email ?: throw IllegalStateException("Google did not return an account address")
        cacheToken(token)
        val previous = _settings.value.account
        val changed = previous != null && previous != email
        if (changed) {
            // Folders and tracks belong to the account they were read from.
            // Signing in as someone else must not leave the previous account's
            // library sitting under the new name.
            _tracks.value = emptyList()
            _scan.value = Scan.Idle
            persistTracks(context, emptyList())
        }
        save {
            it.copy(
                account = email,
                accountName = profile.name?.takeIf(String::isNotBlank),
                folders = if (changed) emptyList() else it.folders,
                needsSignIn = false,
                lastScanAt = if (changed) 0L else it.lastScanAt,
                lastError = null,
            )
        }
    }

    /**
     * Forgets the account and folders on this device. Deliberately does not
     * revoke the OAuth grant: backup shares the same Google account, and
     * withdrawing it here would quietly break that too.
     */
    fun disconnect(context: Context) {
        scanJob?.cancel()
        scanJob = null
        invalidateToken()
        _scan.value = Scan.Idle
        _tracks.value = emptyList()
        persistTracks(context, emptyList())
        _settings.value = Settings()
        prefs.edit {
            clear()
        }
    }

    fun addFolders(folders: List<Folder>) {
        if (folders.isEmpty()) return
        // Later entries win, so a folder re-added under a new name is renamed
        // rather than duplicated under the name it had when it was first picked.
        save { current ->
            current.copy(
                folders = (current.folders + folders).associateBy { it.id }.values.toList(),
            )
        }
    }

    fun removeFolder(id: String) {
        save { it.copy(folders = it.folders.filterNot { folder -> folder.id == id }) }
    }

    fun setIncludeSubfolders(include: Boolean) {
        save { it.copy(includeSubfolders = include) }
    }

    /** The tracks already indexed, for the `local:drive` detail page. */
    suspend fun songs(): List<Song> = _tracks.value

    suspend fun listFolders(context: Context, parentId: String): List<DriveLibraryClient.Entry> =
        withContext(Dispatchers.IO) {
            try {
                DriveLibraryClient.listFolders(token(context), parentId)
            } catch (signIn: NeedsSignIn) {
                save { it.copy(needsSignIn = true) }
                throw signIn
            } catch (unauthorized: DriveLibraryClient.Unauthorized) {
                invalidateToken()
                save { it.copy(needsSignIn = true) }
                throw unauthorized
            }
        }

    /**
     * Re-lists the selected folders and reads each file's tags. The previous
     * index stays in place until the new one is complete, so a failed or
     * cancelled scan never empties a library that was working.
     */
    fun scan(context: Context) {
        if (scanJob?.isActive == true) return
        val application = context.applicationContext as Application
        val current = _settings.value
        if (!current.connected) {
            _scan.value = Scan.Failed(
                application.getString(R.string.drive_library_connect_first),
                needsSignIn = true,
            )
            return
        }
        if (current.folders.isEmpty()) {
            _scan.value = Scan.Failed(application.getString(R.string.drive_library_choose_folder_first))
            return
        }
        scanJob = scope.launch {
            save { it.copy(lastError = null) }
            _scan.value = Scan.Listing(0, 0)
            try {
                val token = token(application)
                val files = DriveLibraryClient.listAudio(
                    token = token,
                    folderIds = current.folders.map { it.id },
                    includeSubfolders = current.includeSubfolders,
                ) { folders, tracks ->
                    _scan.value = Scan.Listing(folders, tracks)
                }
                if (files.isEmpty()) {
                    ensureActive()
                    _tracks.value = emptyList()
                    persistTracks(application, emptyList())
                    save { it.copy(lastScanAt = System.currentTimeMillis(), lastError = null, needsSignIn = false) }
                    LibraryCatalog.refresh(application)
                    _scan.value = Scan.Done(0)
                    return@launch
                }
                val done = AtomicInteger(0)
                val permits = Semaphore(4)
                val indexed = coroutineScope {
                    files.map { file ->
                        async(Dispatchers.IO) {
                            permits.withPermit {
                                val song = readSong(application, file)
                                _scan.value = Scan.Reading(done.incrementAndGet(), files.size)
                                song
                            }
                        }
                    }.awaitAll()
                }
                ensureActive()
                _tracks.value = indexed
                persistTracks(application, indexed)
                save { it.copy(lastScanAt = System.currentTimeMillis(), lastError = null, needsSignIn = false) }
                LibraryCatalog.refresh(application)
                _scan.value = Scan.Done(indexed.size)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (signIn: NeedsSignIn) {
                save { it.copy(needsSignIn = true) }
                _scan.value = Scan.Failed(
                    application.getString(R.string.drive_library_scan_needs_sign_in),
                    needsSignIn = true,
                )
            } catch (unauthorized: DriveLibraryClient.Unauthorized) {
                invalidateToken()
                save { it.copy(needsSignIn = true) }
                _scan.value = Scan.Failed(
                    application.getString(R.string.drive_library_scan_needs_sign_in),
                    needsSignIn = true,
                )
            } catch (error: Exception) {
                val message = error.message ?: error.javaClass.simpleName
                save { it.copy(lastError = message) }
                _scan.value = Scan.Failed(message)
            }
        }
    }

    /**
     * A token for the connected account, refreshing in place when it ages out.
     * Serialized so a scan's parallel readers do not each mint one.
     */
    suspend fun token(context: Context): String = tokenMutex.withLock {
        val now = System.currentTimeMillis()
        cachedToken?.let { if (now - cachedAt < TOKEN_LIFETIME_MS) return it }
        val account = _settings.value.account ?: throw NeedsSignIn()
        when (val outcome = DriveAuth.authorize(context, account, setOf(DriveAuth.SCOPE_READONLY))) {
            is DriveAuth.Outcome.Granted -> {
                cacheToken(outcome.accessToken)
                outcome.accessToken
            }
            is DriveAuth.Outcome.NeedsConsent -> {
                save { it.copy(needsSignIn = true) }
                throw NeedsSignIn()
            }
        }
    }

    /** The same token for a blocking data-source open on a loader thread. */
    fun tokenBlocking(): String {
        if (!::app.isInitialized) throw IllegalStateException("DriveLibrary is not initialized")
        return runBlocking { token(app) }
    }

    fun invalidateToken() {
        cachedToken = null
        cachedAt = 0L
    }

    private fun cacheToken(token: String) {
        cachedToken = token
        cachedAt = System.currentTimeMillis()
    }

    private fun readSong(context: Context, file: DriveLibraryClient.Entry): Song {
        val fallback = file.name.substringBeforeLast('.').ifBlank { file.name }
        var title = fallback
        var artist = "Unknown Artist"
        var album: String? = null
        var duration: String? = null
        var trackNumber: Int? = null
        var artwork: String? = null

        if (file.sizeBytes > 0) {
            // Fail with NeedsSignIn here rather than inside the retriever's
            // native reads, which would lose the exception type.
            tokenBlocking()
            val retriever = MediaMetadataRetriever()
            val source = DriveMediaDataSource(file.id, file.sizeBytes) { tokenBlocking() }
            try {
                retriever.setDataSource(source)
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                    ?.takeIf(String::isNotBlank)?.let { title = it }
                val artistTag = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                    ?.takeIf(String::isNotBlank)
                    ?: retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST)
                        ?.takeIf(String::isNotBlank)
                if (artistTag != null) artist = artistTag
                album = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
                    ?.takeIf(String::isNotBlank)
                duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull()?.let(::formatDuration)
                trackNumber = LocalMediaRepository.trackNumberFromTag(
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER),
                )
                artwork = LocalMediaRepository.cachedEmbeddedArt(
                    File(context.cacheDir, ART_DIR),
                    "drive-${file.id}",
                    retriever.embeddedPicture,
                )
            } catch (signIn: NeedsSignIn) {
                throw signIn
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // A container the retriever cannot open still plays; it just
                // arrives with the filename and whatever the listing said.
            } finally {
                runCatching { retriever.release() }
                runCatching { source.close() }
            }
        }

        return Song(
            videoId = DriveLibraryConfig.idFor(file.id),
            title = title,
            artist = artist,
            thumbnailUrl = artwork,
            durationText = duration,
            albumName = album,
            localUri = DriveLibraryConfig.streamUri(file.id, file.sizeBytes),
            playbackSource = "Google Drive",
            playbackSourceType = PlaybackSourceType.BROWSE,
            playbackSourceId = DriveLibraryConfig.BROWSE_ID,
            trackNumber = trackNumber,
            downloadFormat = file.name.substringAfterLast('.', "").takeIf { it.isNotBlank() },
            localDateModifiedSeconds = runCatching { Instant.parse(file.modifiedAt).epochSecond }
                .getOrNull(),
        )
    }

    private fun formatDuration(ms: Long): String? {
        if (ms <= 0) return null
        val seconds = ms / 1000
        return String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
    }

    private fun readSettings(): Settings = Settings(
        account = prefs.getString(KEY_ACCOUNT, null),
        accountName = prefs.getString(KEY_ACCOUNT_NAME, null),
        folders = foldersFromJson(prefs.getString(KEY_FOLDERS, null)),
        includeSubfolders = prefs.getBoolean(KEY_SUBFOLDERS, true),
        needsSignIn = prefs.getBoolean(KEY_NEEDS_SIGN_IN, false),
        lastScanAt = prefs.getLong(KEY_LAST_SCAN, 0L),
        lastError = prefs.getString(KEY_LAST_ERROR, null),
    )

    private fun save(transform: (Settings) -> Settings) = synchronized(this) {
        val updated = transform(_settings.value)
        _settings.value = updated
        if (!::prefs.isInitialized) return
        prefs.edit {
            putString(KEY_ACCOUNT, updated.account)
            putString(KEY_ACCOUNT_NAME, updated.accountName)
            putString(KEY_FOLDERS, foldersToJson(updated.folders))
            putBoolean(KEY_SUBFOLDERS, updated.includeSubfolders)
            putBoolean(KEY_NEEDS_SIGN_IN, updated.needsSignIn)
            putLong(KEY_LAST_SCAN, updated.lastScanAt)
            putString(KEY_LAST_ERROR, updated.lastError)
        }
    }

    private fun foldersToJson(folders: List<Folder>): String = JSONArray().apply {
        folders.forEach { folder ->
            put(JSONObject().apply {
                put("id", folder.id)
                put("name", folder.name)
            })
        }
    }.toString()

    private fun foldersFromJson(raw: String?): List<Folder> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    val item = array.getJSONObject(index)
                    val id = item.optString("id").takeIf(String::isNotBlank) ?: continue
                    add(Folder(id, item.optString("name", id)))
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun tracksFile(context: Context): File = File(context.filesDir, TRACKS_FILE)

    private fun persistTracks(context: Context, songs: List<Song>) {
        runCatching {
            val array = JSONArray()
            songs.forEach { song ->
                array.put(JSONObject().apply {
                    put("videoId", song.videoId)
                    put("title", song.title)
                    put("artist", song.artist)
                    put("thumbnailUrl", song.thumbnailUrl)
                    put("durationText", song.durationText)
                    put("albumName", song.albumName)
                    put("localUri", song.localUri)
                    put("trackNumber", song.trackNumber)
                    put("format", song.downloadFormat)
                    put("modified", song.localDateModifiedSeconds)
                })
            }
            tracksFile(context).writeText(array.toString())
        }
    }

    private fun readTracks(context: Context): List<Song> {
        val file = tracksFile(context)
        if (!file.isFile) return emptyList()
        return runCatching {
            val array = JSONArray(file.readText())
            buildList {
                for (index in 0 until array.length()) {
                    val item = array.getJSONObject(index)
                    val videoId = item.optString("videoId").takeIf(String::isNotBlank) ?: continue
                    add(
                        Song(
                            videoId = videoId,
                            title = item.optString("title", videoId),
                            artist = item.optString("artist", "Unknown Artist"),
                            thumbnailUrl = item.optString("thumbnailUrl").takeIf(String::isNotBlank),
                            durationText = item.optString("durationText").takeIf(String::isNotBlank),
                            albumName = item.optString("albumName").takeIf(String::isNotBlank),
                            localUri = item.optString("localUri").takeIf(String::isNotBlank),
                            playbackSource = "Google Drive",
                            playbackSourceType = PlaybackSourceType.BROWSE,
                            playbackSourceId = DriveLibraryConfig.BROWSE_ID,
                            trackNumber = item.optInt("trackNumber", 0).takeIf { it > 0 },
                            downloadFormat = item.optString("format").takeIf { it.isNotBlank() },
                            localDateModifiedSeconds = item.optLong("modified", 0L).takeIf { it > 0 },
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }
}
