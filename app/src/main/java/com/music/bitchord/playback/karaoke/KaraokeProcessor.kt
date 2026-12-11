package com.music.bitchord.playback.karaoke

import android.os.Process
import android.util.Log
import com.music.bitchord.playback.audio.AudioBlock
import com.music.bitchord.playback.audio.FloatAudioProcessor
import java.util.concurrent.locks.LockSupport
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Karaoke stage: takes the song's separated vocals out of the music as it plays.
 *
 * ```
 * out = music - (1 - level) * vocals
 * ```
 *
 * The song keeps playing from its own file. Only the voice is removed, which is
 * what lets everything else about playback stay as it was: the decoder, the
 * gapless moves, the EQ and the spatial stage all still see the song.
 *
 * ## Why the alignment is measured
 *
 * Subtraction only works when the vocals line up with the music to the sample,
 * and the stem was decoded by a different decoder than the one playing: the two
 * can differ by a few milliseconds at the start, and a few milliseconds is
 * enough to turn a cancellation into a comb. So this never assumes. A
 * background thread keeps the last [ALIGN_SECONDS] of what is playing and
 * cross-correlates it against the stem over ±[MAX_LAG_MS] ms; only when the
 * match is clear ([MIN_MATCH]) does the subtraction glide in, and it glides out
 * again if the two stop matching.
 *
 * ## Where it is reading
 *
 * The position comes from the sink, block by block, so a seek re-aims the stage
 * at once. The song's own vocals are used wherever they have been separated to;
 * before that, and while the song's own are still being made, the quick
 * stand-in is used, so karaoke takes effect from the first second.
 */
class KaraokeProcessor(
    private val source: StemSource = StemSource { id, quick ->
        KaraokeStems.reader(id, if (quick) KaraokeStems.Store.Quick else KaraokeStems.Store.Full)
    },
) : FloatAudioProcessor {

    /** Where the stage gets the vocals for a song: the song's own, or the quick stand-in. */
    fun interface StemSource {
        fun reader(id: String, quick: Boolean): KaraokeStem?
    }

    /** Whether the listener has karaoke switched on. */
    @Volatile
    var enabled: Boolean = false

    /** How much of the mix is kept: 1 the song untouched, 0 the instrumental. */
    @Volatile
    var vocalGain: Float = DEFAULT_VOCAL_GAIN
        set(value) {
            field = value.coerceIn(0f, 1f)
        }

    /** The song whose vocals are being taken out; set by the service as the queue moves. */
    @Volatile
    var trackId: String? = null

    /** The offset the vocals are read at, and the song it was found for (null until they line up). */
    val alignment: Pair<String?, Long> get() = matchedFor to lag

    private var sampleRate = 0
    private var stereo = false
    private var position = 0L

    private var stem: KaraokeStem? = null
    private var stemFor: String? = null
    private var retryAt = 0L
    private var notedMissing: String? = null

    private var vocals = FloatArray(0)
    private var gain = 0f

    private val ringLock = Any()
    private var ring = FloatArray(0)
    private var ringEnd = 0L
    private var ringFilled = 0
    private var ringId: String? = null

    @Volatile private var lag = 0L
    @Volatile private var matchedFor: String? = null
    @Volatile private var recheck = true
    @Volatile private var alignerParked = false

    private val aligner = Thread({ alignLoop() }, "BitChordKaraokeAlign").apply {
        isDaemon = true
        start()
    }

    /**
     * Told by the sink where the block about to be processed sits in the song.
     *
     * The frame counter is advanced by the blocks themselves and only re-aimed
     * here, because a timestamp is not a frame count: converting back and forth
     * through microseconds rounds, and a one-sample error is enough to turn the
     * cancellation into a comb. So a block that continues where the last one
     * ended is ignored, and one that does not is a seek.
     */
    fun setPositionUs(presentationTimeUs: Long) {
        if (presentationTimeUs < 0 || sampleRate <= 0) return
        val next = presentationTimeUs * sampleRate / 1_000_000L
        if (abs(next - position) <= SEEK_TOLERANCE_FRAMES) return
        position = next
        recheck = true
    }

    override fun configure(sampleRate: Int, channelCount: Int) {
        this.sampleRate = sampleRate
        this.stereo = channelCount == 2
        if (vocals.size != MAX_BLOCK_FRAMES * 2) vocals = FloatArray(MAX_BLOCK_FRAMES * 2)
        synchronized(ringLock) {
            ring = FloatArray(maxOf(0, sampleRate * ALIGN_SECONDS))
            ringEnd = 0
            ringFilled = 0
            ringId = null
        }
        position = 0
        gain = 0f
        retryAt = 0
    }

    override fun process(block: AudioBlock) {
        if (!enabled || !stereo || sampleRate <= 0) {

            gain = 0f
            return
        }
        val frames = block.frameCount
        if (frames <= 0 || frames > MAX_BLOCK_FRAMES) return
        val id = trackId
        // The ring holds the mix, so it is written before anything is taken out.
        remember(block, frames, id)
        if (id == null) {
            gain = 0f
            position += frames
            return
        }
        val reader = readerFor(id)
        if (reader == null) {
            if (notedMissing != id) {
                notedMissing = id
                KaraokeLog.event("STAGE", "no vocals on disk for $id yet: playing the mix")
            }
            gain = 0f
            position += frames
            return
        }
        val real = reader.read(position + lag, frames, vocals)

        if (real <= 0) {
            if (notedMissing != "$id-end") {
                notedMissing = "$id-end"
                KaraokeLog.event("STAGE", "the vocals for $id end at frame $position; mix from here")
            }
            gain = 0f
            position += frames
            return
        }
        val target = if (matchedFor == id) 1f else 0f
        val step = frames.toFloat() / (FADE_SECONDS * sampleRate)
        gain = if (gain < target) min(target, gain + step) else max(target, gain - step)
        val take = (1f - vocalGain) * gain
        if (take > 0f) {
            val samples = block.samples
            for (index in 0 until real * 2) samples[index] -= vocals[index] * take
        }
        position += frames
    }

    /** Opens the song's vocals, retrying every quarter second while there are none to open. */
    private fun readerFor(id: String): KaraokeStem? {
        val current = stem
        if (stemFor == id && current != null) return current
        if (stemFor == id && position < retryAt) return null
        stemFor = id
        retryAt = position + sampleRate / 4
        current?.close()
        val full = source.reader(id, false)
        stem = full ?: source.reader(id, true)
        stem?.let {
            KaraokeLog.event(
                "STAGE",
                "vocals for $id: ${if (full != null) "the song's own" else "the quick stand-in"}, ${it.meta.totalFrames} frames",
            )
            notedMissing = null
        }
        return stem
    }

    private fun remember(block: AudioBlock, frames: Int, id: String?) {
        if (id == null) return
        synchronized(ringLock) {
            if (ring.isEmpty()) return
            if (ringId != id) {
                ringId = id
                ringEnd = 0
                ringFilled = 0
            }
            val size = ring.size
            for (index in 0 until frames) {
                val at = ((ringEnd + index) % size).toInt()
                ring[at] = (block.samples[index * 2] + block.samples[index * 2 + 1]) * 0.5f
            }
            ringEnd += frames
            ringFilled = min(ringFilled + frames, size)
        }
    }

    override fun flush() {
        position = 0
        gain = 0f
        retryAt = 0
        recheck = true
        synchronized(ringLock) {
            ringEnd = 0
            ringFilled = 0
        }
    }

    override fun reset() {
        stem?.close()
        stem = null
        stemFor = null
        sampleRate = 0
        stereo = false
        position = 0
        gain = 0f
        vocals = FloatArray(0)
        synchronized(ringLock) {
            ring = FloatArray(0)
            ringEnd = 0
            ringFilled = 0
            ringId = null
        }
    }

    private fun alignLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        var lastCheck = 0L
        var misses = 0
        while (true) {
            try {
                Thread.sleep(if (matchedFor == null) 250 else 400)
            } catch (_: InterruptedException) {
                return
            }
            if (!enabled) {
                alignerParked = true
                while (!enabled) {
                    LockSupport.parkNanos(PARK_NS)
                    if (Thread.currentThread().isInterrupted) return
                }
                alignerParked = false
                continue
            }
            val id = trackId ?: continue
            val locked = matchedFor == id
            val now = System.currentTimeMillis()
            if (locked && !recheck && now - lastCheck < RECHECK_MS) continue
            lastCheck = now
            recheck = false
            val result = alignNow() ?: run {
                if (locked && ++misses >= 2) {
                    Log.i(TAG, "$id no longer lines up: vocals left in")
                    KaraokeLog.event("STAGE", "$id no longer lines up: vocals left in")
                    matchedFor = null
                }
                continue
            }
            misses = 0
            if (!locked || lag != result.second) {
                Log.i(TAG, "lined up $id: offset ${result.second} frames, match ${"%.2f".format(result.first)}")
                KaraokeLog.event(
                    "STAGE",
                    "lined up $id: offset ${result.second} frames, match ${"%.2f".format(result.first)}",
                )
            }
        }
    }

    /**
     * Compares the last [ALIGN_SECONDS] of what is playing with the stem and
     * locks on when they clearly match. Returns the match strength and the lag
     * it settled on, or null when there is nothing to compare yet (or no
     * match at all).
     */
    internal fun alignNow(): Pair<Float, Long>? {
        val id = trackId ?: return null
        val window = synchronized(ringLock) {
            if (ring.isEmpty() || ringId != id || ringFilled < ring.size) return@synchronized null
            val size = ring.size
            val copy = FloatArray(size)
            for (index in 0 until size) copy[index] = ring[((ringEnd - size + index) % size).toInt()]
            copy to (ringEnd - size)
        } ?: return null
        val result = match(id, window.first, window.second) ?: return null
        if (result.second < MIN_MATCH) return null
        lag = result.first
        matchedFor = id
        return result.second to result.first
    }

    /**
     * Where [music], the last [ALIGN_SECONDS] of what is playing, sits in the
     * song's vocals: the lag in frames that makes them line up, and how well
     * they match there (1 is the same signal, 0 nothing in common).
     */
    private fun match(id: String, music: FloatArray, start: Long): Pair<Long, Float>? {
        val reader = source.reader(id, false) ?: source.reader(id, true) ?: return null
        return reader.use { stem ->
            val maxLag = sampleRate * MAX_LAG_MS / 1000
            val span = music.size + 2 * maxLag
            val stereo = FloatArray(span * 2)
            if (stem.read(start - maxLag, span, stereo) < span - maxLag) return null
            val vocals = FloatArray(span) { (stereo[it * 2] + stereo[it * 2 + 1]) * 0.5f }
            var vocalsEnergy = 0.0
            for (value in vocals) vocalsEnergy += value * value
            var musicEnergy = 0.0
            for (value in music) musicEnergy += value * value
            if (vocalsEnergy / span < 1e-6 || musicEnergy / music.size < 1e-6) return 0L to -1f
            var size = 1
            while (size < span) size = size shl 1
            val fft = KaraokeFft(size)
            val ar = DoubleArray(size)
            val ai = DoubleArray(size)
            val br = DoubleArray(size)
            val bi = DoubleArray(size)
            for (index in music.indices) ar[index] = music[index].toDouble()
            for (index in vocals.indices) br[index] = vocals[index].toDouble()
            fft.transform(ar, ai)
            fft.transform(br, bi)
            // conj(A)·B: c[L] = sum a[n]·b[n+L]
            for (k in 0 until size) {
                val re = ar[k] * br[k] + ai[k] * bi[k]
                val im = ar[k] * bi[k] - ai[k] * br[k]
                ar[k] = re
                ai[k] = im
            }
            fft.transform(ar, ai, inverse = true)
            var best = 0
            var bestValue = Double.NEGATIVE_INFINITY
            for (lag in 0..2 * maxLag) if (ar[lag] > bestValue) { bestValue = ar[lag]; best = lag }
            var alignedEnergy = 0.0
            for (index in best until best + music.size) {
                val value = vocals.getOrElse(index) { 0f }
                alignedEnergy += value * value
            }
            val rho = (bestValue / sqrt(musicEnergy * alignedEnergy.coerceAtLeast(1e-12))).toFloat()
            (best - maxLag).toLong() to rho
        }
    }

    companion object {
        private const val TAG = "KaraokeProcessor"

        /** Quiet enough to sing over, loud enough to find the melody. */
        const val DEFAULT_VOCAL_GAIN = 0.15f

        private const val MAX_BLOCK_FRAMES = 8192

        /** A block never jumps further than this from where the last one ended. */
        private const val SEEK_TOLERANCE_FRAMES = 22_050L

        /** How much of what is playing is kept to line the vocals up against. */
        private const val ALIGN_SECONDS = 2

        /** How far the two decodes are allowed to differ. */
        private const val MAX_LAG_MS = 150

        /** Below this the two are not the same audio, and subtracting would be worse than not. */
        private const val MIN_MATCH = 0.2f

        /** How often a lined-up song is checked again, in case a seek moved it. */
        private const val RECHECK_MS = 20_000L

        /** How long the subtraction takes to come in or go out, so neither is a click. */
        private const val FADE_SECONDS = 0.15f

        private const val PARK_NS = 30_000_000_000L
    }
}
