package com.music.bitchord.playback.karaoke

import android.content.Context
import android.net.Uri
import android.util.Log
import com.music.bitchord.data.Http
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * The karaoke separation weights, on disk in `filesDir`.
 *
 * The model is tens of megabytes, so it is not packaged: it is downloaded the
 * first time karaoke is switched on, or imported from a file the listener
 * already has. Nothing here decides whether karaoke runs -- the processor does,
 * and until there is a file it simply has no separator and stays out of the way.
 *
 * ## Where the download comes from
 *
 * [MODEL]'s url, size and hash are pinned, so what arrives is checked before
 * anything opens it: a mirror that starts serving something else, or a proxy
 * that truncates the transfer, fails the download instead of installing a file
 * the separator would then load. Zero size or an empty hash means the entry is
 * not pinned, and a download is refused rather than accepted unverified.
 */
object KaraokeModels {

    /**
     * @param predictsVocal true when the graph answers with the vocal rather
     *   than the instrumental, in which case the instrumental is what the mix
     *   has left once the answer is subtracted.
     */
    class Model(
        val fileName: String,
        val url: String,
        val bytes: Long,
        val sha256: String,
        val predictsVocal: Boolean,
    )

    /**
     * MDX-Net 2-stem vocal model, the smallest of the UVR exports at 28 MB.
     *
     * Chosen over the larger exports on the audio-separator benchmark, where
     * its instrumental scores 15.1 dB against 15.4 for the best of them, and
     * over the 12-second-window sibling of the same size, which costs twice the
     * latency for 0.3 dB. It answers with the vocal, so the processor's
     * instrumental is the mix minus this output.
     *
     * Served from UVR's own model repository rather than mirrored here: that is
     * the copy every other UVR front end installs, and the hash below is the
     * one that repository publishes.
     */
    val MODEL = Model(
        fileName = "kuielab_b_vocals.onnx",
        url = "https://github.com/TRvlvr/model_repo/releases/download/all_public_uvr_models/kuielab_b_vocals.onnx",
        bytes = 29_703_204L,
        sha256 = "9b7dcb9d878acb0f3e64ff3fd27750faae96577013f6d50f5996875bf4250713",
        predictsVocal = true,
    )

    sealed interface State {
        /** On disk and ready to be opened. */
        data object Ready : State
        /** Not on disk and nothing fetching it. */
        data object Missing : State
        data class Downloading(val fraction: Float) : State
        data object Failed : State
    }

    private const val TAG = "KaraokeModels"

    private val _state = MutableStateFlow<State>(State.Missing)
    val state: StateFlow<State> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    @Volatile private var filesDir: File? = null
    private var job: Job? = null

    /** True when the release asset has published contents this build can verify. */
    val isPinned: Boolean get() = MODEL.bytes > 0 && MODEL.sha256.isNotEmpty()

    fun install(context: Context) {
        synchronized(lock) {
            if (filesDir != null) return
            filesDir = context.applicationContext.filesDir
        }
        _state.value = if (isPresent()) State.Ready else State.Missing
    }

    fun file(): File? = filesDir?.let { File(it, MODEL.fileName) }

    fun isReady(): Boolean = isPresent()

    fun requestDownload() {
        synchronized(lock) {
            if (filesDir == null || job?.isActive == true) return
            if (isPresent()) {
                _state.value = State.Ready
                return
            }
            if (!isPinned) {
                // Nothing to verify against yet: refusing beats fetching an
                // asset of unknown provenance into a path the app will load.
                Log.w(TAG, "Karaoke model asset is not pinned in this build; import a file instead")
                _state.value = State.Failed
                return
            }
            job = scope.launch { fetch() }
        }
    }

    /**
     * Copies a model the listener picked into place.
     *
     * The copy lands under a `.part` name and is renamed only once complete,
     * so a cancelled import cannot leave a truncated file that the separator
     * would then try to open.
     */
    fun importFrom(context: Context, uri: Uri): Boolean {
        val target = file() ?: return false
        synchronized(lock) {
            if (job?.isActive == true) return false
        }
        return runCatching {
            val part = File(target.parentFile, "${MODEL.fileName}.part")
            context.contentResolver.openInputStream(uri)?.use { input ->
                part.outputStream().use { output -> input.copyTo(output, 256 * 1024) }
            } ?: throw IOException("Could not open the chosen file")
            if (part.length() == 0L) throw IOException("The chosen file is empty")
            if (isPinned && part.length() != MODEL.bytes) {
                throw IOException("The chosen file is ${part.length()} bytes, expected ${MODEL.bytes}")
            }
            if (!part.renameTo(target)) throw IOException("Could not move the model into place")
            Log.i(TAG, "Karaoke model imported (${target.length()} bytes)")
            _state.value = State.Ready
            true
        }.onFailure {
            Log.w(TAG, "Karaoke model import failed", it)
            _state.value = State.Failed
        }.getOrDefault(false)
    }

    fun delete(): Boolean {
        return synchronized(lock) {
            if (job?.isActive == true) return false
            file()?.let { file ->
                file.delete()
                File(file.parentFile, "${MODEL.fileName}.part").delete()
            }
            _state.value = State.Missing
            true
        }
    }

    private fun isPresent(): Boolean {
        val file = file() ?: return false
        if (!file.isFile || file.length() == 0L) return false
        return !isPinned || file.length() == MODEL.bytes
    }

    private fun fetch() {
        val target = file() ?: return
        val part = File(target.parentFile, "${MODEL.fileName}.part")
        val url = MODEL.url
        _state.value = State.Downloading(0f)
        try {
            Log.i(TAG, "Fetching $url")
            Http.client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                val body = response.body ?: throw IOException("Empty body")
                val digest = MessageDigest.getInstance("SHA-256")
                var read = 0L
                body.byteStream().use { input ->
                    part.outputStream().use { output ->
                        val buffer = ByteArray(256 * 1024)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            digest.update(buffer, 0, count)
                            read += count
                            _state.value = State.Downloading(
                                (read.toFloat() / MODEL.bytes).coerceIn(0f, 1f),
                            )
                        }
                    }
                }
                val hash = digest.digest().joinToString("") { "%02x".format(it) }
                if (read != MODEL.bytes || hash != MODEL.sha256) {
                    throw IOException("Verification failed ($read bytes, sha256 $hash)")
                }
            }
            if (!part.renameTo(target)) throw IOException("Could not move the model into place")
            _state.value = State.Ready
            Log.i(TAG, "Karaoke model ready")
        } catch (e: Exception) {
            part.delete()
            Log.w(TAG, "Karaoke model download failed", e)
            _state.value = State.Failed
        }
    }
}
