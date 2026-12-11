package com.music.bitchord.playback.karaoke

import android.content.Context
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
import java.util.zip.ZipInputStream

/**
 * The Spleeter networks karaoke separates with.
 *
 * One download, the same bundle Prism ships: Deezer's Spleeter 2-stems as
 * sherpa-onnx exported it in fp16, a 36 MB zip holding `vocals.fp16.onnx` and
 * `accompaniment.fp16.onnx`. Both rungs of the model come from it -- `Full`
 * runs the pair, `Light` the voice's alone -- so there is nothing else to
 * fetch and no second model to keep in step.
 *
 * The zip is verified against the published hash and extracted only once it
 * checks out; the archive is deleted afterwards, since the app loads the
 * networks, not the archive.
 */
object KaraokeModels {

    private const val TAG = "KaraokeModels"
    private const val FOLDER = "karaoke-models"
    private const val VOCALS = "vocals.fp16.onnx"
    private const val ACCOMPANIMENT = "accompaniment.fp16.onnx"

    class Model(val fileName: String, val url: String, val bytes: Long, val sha256: String)

    /** Spleeter's 2-stem fp16 export, as Prism publishes it (GPL-3.0, like this app). */
    val MODEL = Model(
        fileName = "spleeter-2stems-fp16.zip",
        url = "https://github.com/Yigder/Prism/releases/download/models-v1/sing-spleeter-2stems-fp16.zip",
        bytes = 36_366_462L,
        sha256 = "58d3320c8161d28d70e28b0cb10d05ff5c15a5c806a3581fb720a52c41cfccb1",
    )

    sealed interface State {
        data object Ready : State
        data object Missing : State
        data class Downloading(val fraction: Float) : State
        data object Failed : State
    }

    private val _state = MutableStateFlow<State>(State.Missing)
    val state: StateFlow<State> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    @Volatile private var folder: File? = null
    private var job: Job? = null

    fun install(context: Context) {
        synchronized(lock) {
            if (folder != null) return
            folder = File(context.applicationContext.filesDir, FOLDER).apply { mkdirs() }
        }
        _state.value = if (isReady()) State.Ready else State.Missing
        KaraokeLog.event("MODEL", "install: ${_state.value::class.simpleName} at ${folder?.absolutePath}")
    }

    fun vocals(): File? = folder?.let { File(it, VOCALS) }

    fun accompaniment(): File? = folder?.let { File(it, ACCOMPANIMENT) }

    fun isReady(): Boolean =
        vocals()?.let { it.isFile && it.length() > 0 } == true &&
            accompaniment()?.let { it.isFile && it.length() > 0 } == true

    /** Fetches the bundle unless it is already here or on its way. */
    fun requestDownload() {
        synchronized(lock) {
            if (folder == null || job?.isActive == true) return
            if (isReady()) {
                _state.value = State.Ready
                return
            }
            job = scope.launch { fetch() }
        }
    }

    /** Blocks until the bundle is ready, the download fails, or [timeoutMs] passes. */
    fun awaitReady(timeoutMs: Long): Boolean {
        val until = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < until) {
            if (isReady()) return true
            when (_state.value) {
                is State.Failed -> return false
                is State.Missing -> requestDownload()
                else -> Unit
            }
            Thread.sleep(250)
        }
        return isReady()
    }

    fun delete(): Boolean = synchronized(lock) {
        if (job?.isActive == true) return false
        folder?.listFiles()?.forEach { it.delete() }
        _state.value = State.Missing
        true
    }

    /** How much room the networks take, for the settings row. */
    fun bytes(): Long = folder?.listFiles()?.sumOf { it.length() } ?: 0L

    private fun fetch() {
        val part = File(folder, "${MODEL.fileName}.part")
        _state.value = State.Downloading(0f)
        try {
            Log.i(TAG, "Fetching ${MODEL.url}")
            KaraokeLog.event("MODEL", "fetch ${MODEL.bytes} bytes from ${MODEL.url}")
            Http.client.newCall(Request.Builder().url(MODEL.url).build()).execute().use { response ->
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
                            _state.value = State.Downloading((read.toFloat() / MODEL.bytes).coerceIn(0f, 1f))
                            val percent = (read * 100 / MODEL.bytes).toInt()
                            val before = ((read - count) * 100 / MODEL.bytes).toInt()
                            if (percent / 25 != before / 25) {
                                KaraokeLog.event("MODEL", "downloaded $percent%")
                            }
                        }
                    }
                }
                val hash = digest.digest().joinToString("") { "%02x".format(it) }
                if (read != MODEL.bytes || hash != MODEL.sha256) {
                    throw IOException("Verification failed ($read bytes, sha256 $hash)")
                }
            }
            KaraokeLog.event("MODEL", "sha256 verified, extracting")
            extract(part)
            _state.value = if (isReady()) State.Ready else State.Failed
            KaraokeLog.event("MODEL", "extracted: ${bytes()} bytes on disk, ${_state.value::class.simpleName}")
            Log.i(TAG, "Spleeter ready (${bytes() / 1024 / 1024} MB)")
        } catch (e: Exception) {
            Log.w(TAG, "Spleeter download failed", e)
            KaraokeLog.failure("MODEL", "download failed", e)
            _state.value = State.Failed
        } finally {
            part.delete()
        }
    }

    /** Unpacks the two networks out of the archive, only those two. */
    private fun extract(archive: File) {
        val into = folder ?: throw IOException("No model folder")
        ZipInputStream(archive.inputStream().buffered()).use { zip ->
            var entry = zip.nextEntry
            var found = 0
            while (entry != null) {
                val name = File(entry.name).name
                if (name == VOCALS || name == ACCOMPANIMENT) {
                    val part = File(into, "$name.part")
                    part.outputStream().use { output -> zip.copyTo(output, 256 * 1024) }
                    if (!part.renameTo(File(into, name))) throw IOException("Could not place $name")
                    found++
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
            if (found != 2) throw IOException("The archive held $found networks, expected 2")
        }
    }
}
