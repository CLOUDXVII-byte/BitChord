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
 * The model is 65-90 MB, so it is not packaged: it is fetched the first time
 * karaoke is switched on, or imported from a file the listener already has.
 * Nothing here decides whether karaoke runs -- the processor does, and until
 * there is a file it simply has no separator and stays out of the way.
 *
 * ## Where the download comes from
 *
 * The same release the Automix models come from, as `model_<fileName>`.
 * [MODEL]'s size and hash are pinned so a release asset cannot be swapped
 * under the app; leaving them at zero means the asset is not published yet,
 * and a download is refused rather than accepted unverified. Importing a local
 * file is the path that works before an asset exists.
 */
object KaraokeModels {

    class Model(val fileName: String, val bytes: Long, val sha256: String)

    private const val RELEASE_URL =
        "https://github.com/kushagrasinghx/BitChord/releases/latest/download/model_"

    /**
     * MDX-Net 2-stem instrumental export.
     *
     * Zero size and empty hash until the asset is published with known
     * contents; see [isPinned].
     */
    val MODEL = Model("karaoke_inst_mdx.onnx", 0L, "")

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
        val url = RELEASE_URL + MODEL.fileName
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
