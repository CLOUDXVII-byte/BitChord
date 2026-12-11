package com.music.bitchord.playback.karaoke

import android.content.Context
import android.media.MediaDataSource
import android.net.Uri
import android.util.Log
import com.music.bitchord.playback.smart.AudioDecoder
import com.music.bitchord.playback.smart.LocalAudioSource
import java.io.OutputStream
import kotlin.math.min

/**
 * Separates one song's vocals, ahead of playback, into [KaraokeStems].
 *
 * Two passes, in the order that gets a vocal to the listener soonest:
 *
 * 1. the quick way, which needs no model and takes seconds -- from the moment
 *    it lands, karaoke works over the whole song, roughly;
 * 2. the song's own vocals, from Spleeter, which take minutes and replace the
 *    stand-in where they reach.
 *
 * Nothing here is on the playback path: the song plays from its own decode
 * throughout, and the stage picks up whatever has been written so far.
 */
class KaraokeStemJob(
    private val context: Context,
    private val id: String,
    private val uri: String,
    durationMs: Long = 0L,
) {

    private val duration = if (durationMs > 0) durationMs else measure()

    private fun measure(): Long {
        val seconds = runCatching {
            open()?.use { AudioDecoder.containerDurationSeconds(it) }
        }.getOrNull() ?: return 0L
        return (seconds * 1000).toLong()
    }

    /** The song for reading; the caller closes it. */
    private fun open(): MediaDataSource? =
        LocalAudioSource.open(context.contentResolver, Uri.parse(uri))

    /** Runs both passes; returns whether the song's own vocals are complete. */
    fun run(abort: () -> Boolean): Boolean {
        KaraokeLog.event("JOB", "start $id: ${duration / 1000} s, ${uri.substringBefore('?')}")
        if (duration <= 0) {
            Log.w(TAG, "No duration for $id: nothing to separate against")
            KaraokeLog.event("JOB", "no duration for $id: nothing to separate against")
            return false
        }
        if (!pass(KaraokeStems.Store.Quick, null, abort)) {
            KaraokeLog.event("JOB", "quick pass failed or was stopped")
            return false
        }
        if (abort()) return false
        KaraokeStems.report(null)
        if (!KaraokeModels.awaitReady(MODEL_WAIT_MS)) {
            Log.i(TAG, "Spleeter is not here; the quick stem stands")
            KaraokeLog.event("JOB", "model never arrived; the quick stem stands")
            return false
        }
        val nets = KaraokeNet.open()
        if (nets == null) {
            KaraokeLog.event("JOB", "networks would not open; the quick stem stands")
            return false
        }
        val done = pass(KaraokeStems.Store.Full, nets, abort)
        KaraokeLog.event("JOB", if (done) "full pass complete" else "full pass stopped short; the quick stem stands")
        if (done) {
            // The song's own vocals reach the whole song now.
            KaraokeStems.delete(id, KaraokeStems.Store.Quick)
        }
        return done
    }

    /**
     * One pass over the song. [nets] null is the quick way.
     *
     * Regions are decoded a minute at a time rather than the whole track, and
     * the resampler keeps its phase across the seam, so the stem has no step at
     * a region boundary. If a chunk of the model takes longer than the audio it
     * covers, the pass steps down (both networks, then the voice's alone) and,
     * if even that is too slow, gives up and leaves the quick stem in place.
     */
    private fun pass(
        store: KaraokeStems.Store,
        nets: Pair<MaskNet, MaskNet>?,
        abort: () -> Boolean,
    ): Boolean {
        val file = KaraokeStems.audio(id, store) ?: return false
        file.parentFile?.mkdirs()
        KaraokeStems.delete(id, store)
        val total = (duration * Spleeter.RATE / 1000).coerceAtLeast(1)
        KaraokeStems.writeMeta(id, KaraokeStem.Meta(Spleeter.RATE, total), store)

        val spleeter = Spleeter(nets?.first, nets?.second, separate = nets != null)
        KaraokeLog.event("JOB", "${store.name.lowercase()} pass begins over $duration ms")
        var slow = 0
        spleeter.onChunk = { millis -> if (millis > CHUNK_MS) slow++ }
        val resampler = LinearResampler()
        var done = 0L
        var finished = false

        file.outputStream().buffered().use { out ->
            var atMs = 0L
            while (atMs < duration) {
                if (abort()) return false
                val endMs = min(duration, atMs + REGION_MS)
                val decoded = runCatching {
                    open()?.use {
                        AudioDecoder.decodeRegionStereo(it, atMs / 1000.0, endMs / 1000.0, abort)
                    }
                }.onFailure {
                    Log.w(TAG, "Decode failed at $atMs ms", it)
                    KaraokeLog.failure("JOB", "decode failed at ${atMs / 1000} s", it)
                }.getOrNull() ?: break
                val (pcm, _) = decoded
                KaraokeLog.event(
                    "JOB",
                    "${store.name.lowercase()} region ${atMs / 1000}-${endMs / 1000} s: ${pcm.left.size} frames at ${pcm.sampleRate.toInt()} Hz",
                )
                val samples = resampler.process(pcm.left, pcm.right, pcm.sampleRate)
                spleeter.feed(samples, samples.size / 2)
                done += write(out, spleeter.drain())

                if (spleeter.method == KaraokeSeparation.Full && slow >= 2) {
                    Log.i(TAG, "The pair is slower than the song: the voice's network alone")
                    KaraokeLog.event("JOB", "pair slower than the song: stepping down to the voice's network")
                    spleeter.method = KaraokeSeparation.Light
                    slow = 0
                } else if (spleeter.method == KaraokeSeparation.Light && slow >= 2) {
                    Log.i(TAG, "The model cannot keep up with this song: leaving the quick stem")
                    KaraokeLog.event("JOB", "even the voice's network is slower than the song: giving up")
                    return false
                }
                KaraokeStems.report(
                    KaraokeStems.Progress(
                        trackKey = id,
                        doneFrames = done,
                        totalFrames = total,
                        method = spleeter.ran.name.lowercase(),
                        quick = store == KaraokeStems.Store.Quick,
                    ),
                )
                atMs = endMs
            }
            if (abort()) return false
            done += write(out, spleeter.finish())
            finished = true
        }

        if (!finished) return false
        KaraokeStems.writeMeta(
            id,
            KaraokeStem.Meta(Spleeter.RATE, done, complete = true, method = spleeter.ran.name.lowercase()),
            store,
        )
        KaraokeLog.event("JOB", "${store.name.lowercase()} stem written: $done frames, method ${spleeter.ran.name.lowercase()}")
        return true
    }

    /** PCM16, which is what the reader expects and half the size of anything else. */
    private fun write(out: OutputStream, samples: FloatArray): Long {
        if (samples.isEmpty()) return 0
        val bytes = ByteArray(samples.size * 2)
        var at = 0
        for (value in samples) {
            val sample = (value.coerceIn(-1f, 1f) * 32767f).toInt()
            bytes[at++] = (sample and 0xFF).toByte()
            bytes[at++] = ((sample shr 8) and 0xFF).toByte()
        }
        out.write(bytes)
        return (samples.size / 2).toLong()
    }

    /**
     * Linear resampling to the networks' rate, continuous across regions.
     *
     * The output index is counted for the whole song, not the region, so the
     * phase at a seam is exactly where the previous region left it and the stem
     * has no step at the join.
     */
    private class LinearResampler(private val target: Int = Spleeter.RATE) {

        private var from = 0.0
        private var inBase = 0L
        private var outCount = 0L

        fun process(left: FloatArray, right: FloatArray, rate: Double): FloatArray {
            if (rate == target.toDouble()) {
                inBase += left.size
                val out = FloatArray(left.size * 2)
                for (index in left.indices) {
                    out[index * 2] = left[index]
                    out[index * 2 + 1] = right[index]
                }
                return out
            }
            if (rate != from) {
                from = rate
                inBase = 0
                outCount = 0
            }
            val step = from / target
            val out = FloatArray((left.size / step).toInt() + 2)
            var written = 0
            while (true) {
                val position = outCount * step - inBase
                val index = position.toInt()
                if (index + 1 >= left.size) break
                val fraction = (position - index).toFloat()
                out[written * 2] = left[index] + (left[index + 1] - left[index]) * fraction
                out[written * 2 + 1] = right[index] + (right[index + 1] - right[index]) * fraction
                written++
                outCount++
            }
            inBase += left.size
            return if (written * 2 == out.size) out else out.copyOf(written * 2)
        }
    }

    private companion object {
        const val TAG = "KaraokeStemJob"

        /** A minute of audio per decode, so a pass holds a minute of PCM at most. */
        const val REGION_MS = 60_000L

        /** How long a Spleeter chunk takes to be worth it: the audio it covers. */
        const val CHUNK_MS = 11_900L

        /** Long enough for 36 MB on a slow connection, short enough to give up. */
        const val MODEL_WAIT_MS = 10 * 60_000L
    }
}
