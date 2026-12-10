package com.music.bitchord.playback.karaoke

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.security.MessageDigest

/**
 * Songs' separated vocals, kept on the phone.
 *
 * Two stores, the same shape as Prism's: [QUICK] holds the stand-in vocals that
 * take seconds to make and are used from the moment karaoke is switched on, and
 * the full store holds the song's own, which replace the stand-in where they
 * reach and are deleted once they are complete. A stand-in is worth having
 * because a separation that takes minutes is not something to wait for before
 * the vocal goes.
 *
 * Each song is up to three files: `<id>.pcm` (vocals from the start), `<id>.from.pcm`
 * (vocals from [KaraokeStem.Meta.from] on, when the song was separated from
 * where it was playing first) and `<id>.meta` (the sidecar). The sidecar is
 * written before any audio and rewritten as the work goes, so a stem that was
 * cut short is still readable up to where it got.
 *
 * Least recently used stems are deleted when the store passes [CAP_BYTES],
 * never the ones the player says are in use.
 */
object KaraokeStems {

    private const val TAG = "KaraokeStems"
    private const val MAGIC = "bitchord-karaoke 1"
    private const val PART = ".from.pcm"

    /** Roughly forty minutes of music at 44.1 kHz, 16-bit stereo. */
    const val CAP_BYTES = 400L * 1024 * 1024

    /** Which of the two stores a file belongs to. */
    enum class Store(val folder: String) { Full("stems"), Quick("stems-quick") }

    private var root: File? = null

    /** How far the work on a song has got, for the settings row. */
    data class Progress(
        val trackKey: String,
        val doneFrames: Long,
        val totalFrames: Long,
        val method: String? = null,
        val quick: Boolean = false,
    ) {
        val fraction: Float
            get() = if (totalFrames <= 0) 0f else (doneFrames.toFloat() / totalFrames).coerceIn(0f, 1f)
    }

    private val _progress = MutableStateFlow<Progress?>(null)
    val progress: StateFlow<Progress?> = _progress.asStateFlow()

    fun install(root: File) {
        this.root = root
        Store.entries.forEach { File(root, it.folder).mkdirs() }
    }

    internal fun report(progress: Progress?) {
        _progress.value = progress
    }

    private fun dir(store: Store): File? = root?.let { File(it, store.folder) }

    internal fun audio(id: String, store: Store = Store.Full): File? =
        dir(store)?.let { File(it, "${safe(id)}.pcm") }

    internal fun part(id: String, store: Store = Store.Full): File? =
        dir(store)?.let { File(it, "${safe(id)}$PART") }

    private fun metaFile(id: String, store: Store): File? =
        dir(store)?.let { File(it, "${safe(id)}.meta") }

    fun meta(id: String, store: Store = Store.Full): KaraokeStem.Meta? {
        val file = metaFile(id, store) ?: return null
        if (!file.exists()) return null
        val lines = runCatching { file.readLines() }.getOrNull() ?: return null
        if (lines.firstOrNull() != MAGIC) return null
        val values = lines.drop(1).mapNotNull { line ->
            val at = line.indexOf('=')
            if (at <= 0) null else line.substring(0, at) to line.substring(at + 1)
        }.toMap()
        val rate = values["rate"]?.toIntOrNull()?.takeIf { it > 0 } ?: return null
        val total = values["total"]?.toLongOrNull()?.takeIf { it > 0 } ?: return null
        return KaraokeStem.Meta(
            rate = rate,
            totalFrames = total,
            complete = values["complete"] == "1",
            method = values["method"]?.takeIf { it.isNotEmpty() && it != "null" },
            from = values["from"]?.toLongOrNull() ?: 0L,
        )
    }

    fun writeMeta(id: String, meta: KaraokeStem.Meta, store: Store = Store.Full) {
        val file = metaFile(id, store) ?: return
        runCatching {
            file.writeText(
                buildString {
                    appendLine(MAGIC)
                    appendLine("rate=${meta.rate}")
                    appendLine("total=${meta.totalFrames}")
                    appendLine("complete=${if (meta.complete) 1 else 0}")
                    appendLine("method=${meta.method ?: ""}")
                    appendLine("from=${meta.from}")
                },
            )
        }
    }

    fun complete(id: String, store: Store = Store.Full): Boolean =
        meta(id, store)?.complete == true && (audio(id, store)?.isFile == true)

    /** How much of the song's vocals are on disk, 0..1. */
    fun progressOf(id: String, store: Store = Store.Full): Float {
        val meta = meta(id, store) ?: return 0f
        if (meta.complete) return 1f
        val frames = ((audio(id, store)?.length() ?: 0L) + (part(id, store)?.length() ?: 0L)) /
            KaraokeStem.BYTES_PER_FRAME
        return (frames.toFloat() / meta.totalFrames.coerceAtLeast(1)).coerceIn(0f, 1f)
    }

    /** Opens a song's vocals, complete or still being written; null when there are none yet. */
    fun reader(id: String, store: Store = Store.Full): KaraokeStem? {
        val meta = meta(id, store) ?: return null
        val audio = audio(id, store)?.takeIf { it.isFile } ?: return null
        audio.setLastModified(System.currentTimeMillis())
        return KaraokeStem.open(audio, part(id, store), meta)
    }

    fun delete(id: String, store: Store = Store.Full) {
        audio(id, store)?.delete()
        part(id, store)?.delete()
        metaFile(id, store)?.delete()
    }

    fun clear() {
        Store.entries.forEach { store -> dir(store)?.listFiles()?.forEach { it.delete() } }
        _progress.value = null
    }

    fun bytes(): Long = Store.entries.sumOf { store -> dir(store)?.listFiles()?.sumOf { it.length() } ?: 0L }

    /** Deletes the least recently used stems until the two stores fit in [limit], never [keep]. */
    fun trim(limit: Long = CAP_BYTES, keep: Set<String> = emptySet()) {
        val keepSafe = keep.map { safe(it) }.toSet()
        val files = Store.entries.flatMap { store ->
            dir(store)?.listFiles { file -> file.name.endsWith(".pcm") && !file.name.endsWith(PART) }?.toList()
                ?: emptyList()
        }.sortedBy { it.lastModified() }
        var total = bytes()
        for (file in files) {
            if (total <= limit) break
            val id = file.nameWithoutExtension
            if (id in keepSafe) continue
            val part = File(file.parentFile, "$id$PART")
            val meta = File(file.parentFile, "$id.meta")
            val freed = file.length() + part.length() + meta.length()
            val gone = runCatching { file.delete() }.getOrDefault(false)
            if (gone) {
                part.delete()
                meta.delete()
                total -= freed
            }
        }
        Log.d(TAG, "stems now ${total / 1024 / 1024} MB of ${limit / 1024 / 1024} MB")
    }

    private fun safe(id: String): String =
        MessageDigest.getInstance("SHA-1").digest(id.toByteArray())
            .joinToString("") { "%02x".format(it) }
            .take(32)
}
