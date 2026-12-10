package com.music.bitchord.playback.karaoke

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.max
import kotlin.math.min

/**
 * A song's separated vocals, read at whatever position the song has reached.
 *
 * The file is 16-bit stereo PCM at the song's own sample rate, written in song
 * order by [KaraokeStemJob] while the separation runs, so it is normally read
 * while it is still being written: [read] hands back only the frames that are
 * actually on disk and reports how many those were. What is not there yet is
 * silence in the buffer, which the caller treats as "nothing to take out" and
 * plays the mix through.
 *
 * A song switched to karaoke part way through is separated from where it was
 * playing first, into a second file, and the start of the song after it. Read
 * together through [read] they are one stem; [Meta.from] is the frame the
 * second file starts at.
 */
class KaraokeStem internal constructor(
    private val main: FileChannel,
    private val part: FileChannel?,
    val meta: Meta,
) : AutoCloseable {

    private var buffer = ByteBuffer.allocate(0).order(ByteOrder.LITTLE_ENDIAN)

    /**
     * Fills [out] with [frames] stereo frames from song frame [start],
     * interleaved. Frames the separation has not reached are left as zero.
     * Returns how many frames came off the disk.
     */
    fun read(start: Long, frames: Int, out: FloatArray): Int {
        java.util.Arrays.fill(out, 0, frames * 2, 0f)
        val split = if (part != null && meta.from > 0) meta.from else Long.MAX_VALUE
        var real = copy(main, 0L, 0L, min(framesOn(main), split), start, frames, out)
        if (part != null && meta.from > 0) {
            real += copy(part, meta.from, meta.from, meta.from + framesOn(part), start, frames, out)
        }
        return real
    }

    /** Song frames `[from, to)` of [channel]'s file, wherever they meet the window asked for. */
    private fun copy(
        channel: FileChannel,
        fileStart: Long,
        from: Long,
        to: Long,
        start: Long,
        frames: Int,
        out: FloatArray,
    ): Int {
        val a = maxOf(start, from, 0L)
        val b = minOf(start + frames, to)
        if (b <= a) return 0
        val wanted = (b - a).toInt()
        val need = wanted * BYTES_PER_FRAME.toInt()
        if (buffer.capacity() < need) buffer = ByteBuffer.allocate(need).order(ByteOrder.LITTLE_ENDIAN)
        buffer.clear()
        buffer.limit(need)
        var position = (a - fileStart) * BYTES_PER_FRAME
        while (buffer.hasRemaining()) {
            val got = runCatching { channel.read(buffer, position) }.getOrDefault(-1)
            if (got <= 0) break
            position += got
        }
        buffer.flip()
        var index = ((a - start) * 2).toInt()
        var samples = 0
        while (buffer.remaining() >= 2 && samples < wanted * 2) {
            out[index] = buffer.getShort() / 32768f
            index++
            samples++
        }
        return samples / 2
    }

    private fun framesOn(channel: FileChannel): Long =
        runCatching { channel.size() / BYTES_PER_FRAME }.getOrDefault(0L)

    override fun close() {
        runCatching { main.close() }
        runCatching { part?.close() }
    }

    /** What the sidecar says about a stem; [from] is 0 when it was done from the start in one file. */
    data class Meta(
        val rate: Int,
        val totalFrames: Long,
        val complete: Boolean = false,
        /** The weakest separation used, by [KaraokeSeparation]'s name; null when never measured. */
        val method: String? = null,
        val from: Long = 0,
    )

    companion object {
        const val BYTES_PER_FRAME = 4L

        internal fun open(audio: File, from: File?, meta: Meta): KaraokeStem? = runCatching {
            KaraokeStem(
                RandomAccessFile(audio, "r").channel,
                from?.takeIf { meta.from > 0 && it.isFile }?.let { RandomAccessFile(it, "r").channel },
                meta,
            )
        }.getOrNull()
    }
}
