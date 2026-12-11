package com.music.bitchord.playback.karaoke

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * What karaoke did, in order, for the one question a listener cannot answer
 * from the player: why nothing happened.
 *
 * A separation crosses four places that each fail quietly -- the download, the
 * model, the job's passes, and the stage's alignment -- and from the outside
 * every one of them looks the same: the song plays, the vocal stays. This is a
 * small ring buffer of the decisions along the way, shown in settings on debug
 * builds so a report can say which of the four it was.
 *
 * Disabled outside debug builds, where every call returns before touching a
 * string, so the audio path pays nothing for it.
 */
object KaraokeLog {

    private const val CAPACITY = 400
    private const val TAG = "KaraokeLog"

    private val _lines = MutableStateFlow<List<String>>(emptyList())
    val lines: StateFlow<List<String>> = _lines.asStateFlow()

    private val buffer = ArrayDeque<String>(CAPACITY)
    private val lock = Any()
    private val stamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    @Volatile var enabled: Boolean = false

    fun event(area: String, message: String) = add(area, message)

    fun failure(area: String, message: String, error: Throwable? = null) {
        val detail = error?.let { " — ${it.javaClass.simpleName}: ${it.message}" }.orEmpty()
        add(area, message + detail)
    }

    fun snapshot(): String = synchronized(lock) { buffer.joinToString("\n") }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            _lines.value = emptyList()
        }
    }

    private fun add(area: String, message: String) {
        if (!enabled) return
        val line = "${stamp.format(Date())}  $area  $message"
        synchronized(lock) {
            if (buffer.size >= CAPACITY) buffer.removeFirst()
            buffer.addLast(line)
            _lines.value = buffer.toList()
        }
        Log.d(TAG, line)
    }
}
