package com.music.bitchord.playback.karaoke

import android.util.Log
import com.music.bitchord.playback.audio.AudioBlock
import com.music.bitchord.playback.audio.FloatAudioProcessor
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.cos

/**
 * Karaoke stage: strips the lead vocal out of the mix and puts back as much of
 * it as the listener asks for.
 *
 * ## What it does to the audio
 *
 * A [KaraokeSeparator] is asked for the instrumental of one window at a time.
 * The vocal is whatever the mix has that the instrumental does not --
 * `vocals = mix - instrumental` -- and the stage emits
 * `instrumental + vocals * vocalGain`. At [DEFAULT_VOCAL_GAIN] the singer has a
 * quiet guide track; at 0 the instrumental plays alone; at 1 the output is the
 * mix, bit for bit.
 *
 * Windows overlap by [overlapFrames] and consecutive results are blended with a
 * raised-cosine ramp, because a model that sees a hard cut at each window edge
 * estimates slightly differently on either side of it and the seam is audible
 * as a click. The last [overlapFrames] of each window are held back until the
 * next one is ready, which is where the pipeline's steady-state latency comes
 * from.
 *
 * ## Threading
 *
 * [process] runs on the audio thread and only ever copies: input into the ring,
 * output back out. Separation runs on [executor], one window at a time. While a
 * window is being separated the stage emits fewer frames than it consumes, and
 * the sink's hold path keeps the difference for the next call -- so the audio
 * thread never waits for inference.
 *
 * ## Bypass
 *
 * With no separator attached, karaoke off, or a non-stereo stream, [process]
 * returns without touching the block: the chain downstream then runs on exactly
 * the samples the decoder produced, which is what keeps playback transparent
 * when the feature is unused.
 */
class KaraokeProcessor(
    private val executor: Executor = defaultExecutor(),
    private val defaultWindowSeconds: Float = DEFAULT_WINDOW_SECONDS,
    private val defaultOverlapSeconds: Float = DEFAULT_OVERLAP_SECONDS,
    private val stallTimeoutMs: Long = STALL_TIMEOUT_MS,
) : FloatAudioProcessor {

    /** Whether the listener has karaoke switched on. */
    @Volatile
    var enabled: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            // Starting or stopping mid-song changes what the next block should
            // be, so nothing already separated may survive the switch.
            clearPipeline()
        }

    /** How much of the separated vocal is mixed back in: 0 silent, 1 untouched. */
    @Volatile
    var vocalGain: Float = DEFAULT_VOCAL_GAIN
        set(value) {
            field = value.coerceIn(0f, 1f)
        }

    /** The separator, once the model is on disk and its session is open. */
    @Volatile
    private var separator: KaraokeSeparator? = null

    private val lock = Any()
    private val generation = AtomicInteger(0)

    private var sampleRate = 0
    private var stereo = false
    private var windowFrames = 0
    private var overlapFrames = 0
    private var hopFrames = 0

    private var input = FloatArray(0)
    private var inputHead = 0
    private var inputCount = 0

    private var output = FloatArray(0)
    private var outputHead = 0
    private var outputCount = 0

    private var heldTail = FloatArray(0)
    private var hasTail = false

    @Volatile private var inFlight = false
    @Volatile private var inFlightSinceNanos = 0L

    /**
     * Set when a window took so long that waiting for it would have frozen the
     * music. The stage then plays the mix for the rest of the stream: a feature
     * that cannot keep up costs its effect, never playback.
     */
    @Volatile private var stalled = false

    /**
     * True while this stage is actually changing the signal. The sink reads it
     * to decide whether it may receive fewer frames than it is given.
     */
    val isActive: Boolean
        get() = enabled && stereo && separator != null && windowFrames > 0 && !stalled

    /** Frames currently held back for the next window, for diagnostics. */
    val latencyFrames: Int
        get() = if (isActive) overlapFrames else 0

    /**
     * Whether another block of [frames] fits without dropping anything.
     *
     * The sink asks before it decodes, and returns backpressure to the renderer
     * when the answer is no. Frames dropped from the head of the ring would be
     * a cut in the music; waiting for the separator to catch up is not.
     *
     * Waiting is only allowed to last so long, though: a separator that stops
     * answering would otherwise hold the renderer forever and freeze the track
     * mid-song. Past the deadline the stage gives up and hands the block back
     * untouched.
     */
    fun hasRoom(frames: Int): Boolean = synchronized(lock) {
        if (input.size / 2 == 0 || inputCount + frames <= input.size / 2) return true
        if (!stalledTooLong()) return false
        giveUpLocked()
        true
    }

    /** Replaces the separator; null detaches it and returns the stage to bypass. */
    fun attach(separator: KaraokeSeparator?) {
        val previous = this.separator
        this.separator = separator
        if (previous !== separator) runCatching { previous?.close() }
        stalled = false
        synchronized(lock) { rebuildSizes() }
        clearPipeline()
    }

    fun release() {
        attach(null)
    }

    override fun configure(sampleRate: Int, channelCount: Int) {
        this.sampleRate = sampleRate
        this.stereo = channelCount == 2
        stalled = false
        synchronized(lock) { rebuildSizes() }
        clearPipeline()
    }

    override fun process(block: AudioBlock) {
        if (block.frameCount == 0) return
        if (isActive && stalledTooLong()) {
            giveUp()
            return
        }
        if (!isActive) return

        val frames = block.frameCount
        val expectedGeneration = generation.get()
        var window: FloatArray? = null
        synchronized(lock) {
            appendInputLocked(block.samples, frames)
            if (!inFlight && inputCount >= windowFrames) {
                window = takeWindowLocked()
                inFlight = true
                inFlightSinceNanos = System.nanoTime()
            }
        }

        val ready = window
        if (ready != null) {
            val framesInWindow = windowFrames
            executor.execute { separateWindow(ready, framesInWindow, expectedGeneration) }
        }

        val produced = synchronized(lock) { drainOutputLocked(block.samples, frames) }
        // Fewer frames than the block held is the normal case while a window is
        // being separated; the sink keeps the difference and asks again.
        block.setFrameCount(produced)
    }

    /**
     * Emits whatever the last window was still holding back, so the final
     * overlap is not lost when the stream ends.
     */
    fun finish() {
        synchronized(lock) {
            if (hasTail && overlapFrames > 0) {
                appendOutputLocked(heldTail, 0, overlapFrames)
                hasTail = false
            }
        }
    }

    /**
     * Emits what is left after the stream ends, for the sink to hand to the
     * delegate before it plays out. Returns the frames written, 0 when empty.
     */
    fun drainTail(destination: FloatArray, maxFrames: Int): Int {
        finish()
        return synchronized(lock) { drainOutputLocked(destination, maxFrames) }
    }

    override fun flush() = clearPipeline()

    override fun reset() {
        synchronized(lock) {
            input = FloatArray(0)
            output = FloatArray(0)
            heldTail = FloatArray(0)
            inputHead = 0
            inputCount = 0
            outputHead = 0
            outputCount = 0
            hasTail = false
            inFlight = false
            inFlightSinceNanos = 0L
            stalled = false
            windowFrames = 0
            overlapFrames = 0
            hopFrames = 0
            sampleRate = 0
            stereo = false
        }
        generation.incrementAndGet()
    }

    private fun clearPipeline() {
        generation.incrementAndGet()
        synchronized(lock) {
            inputHead = 0
            inputCount = 0
            outputHead = 0
            outputCount = 0
            hasTail = false
        }
    }

    /**
     * Whether the window being separated has outrun the time it has to answer.
     *
     * The window is a few seconds of audio, so a separator that needs longer
     * than that to answer cannot keep up with the stream at all: every window
     * would arrive after the one after it was due, and the sink would spend the
     * rest of the track waiting. Six seconds is past any phone's inference time
     * for this model and still short enough that giving up is the smaller harm.
     */
    private fun stalledTooLong(): Boolean {
        val started = inFlightSinceNanos
        if (!inFlight || started == 0L) return false
        return (System.nanoTime() - started) / 1_000_000L > stallTimeoutMs
    }

    private fun giveUp() {
        synchronized(lock) { giveUpLocked() }
    }

    private fun giveUpLocked() {
        stalled = true
        Log.e(
            TAG,
            "A window took longer than ${stallTimeoutMs}ms; playing the mix unseparated for this stream",
        )
        clearPipeline()
    }

    private fun rebuildSizes() {
        if (sampleRate <= 0) return
        val attached = separator
        val window = attached?.windowFrames?.takeIf { it > 0 }
            ?: (sampleRate * defaultWindowSeconds).toInt()
        val overlap = (attached?.overlapFrames ?: (sampleRate * defaultOverlapSeconds).toInt())
            .coerceIn(0, window / 2)
        windowFrames = window
        overlapFrames = overlap
        hopFrames = window - overlap

        val inputCapacity = window + hopFrames + MAX_BLOCK_FRAMES
        if (input.size != inputCapacity * 2) input = FloatArray(inputCapacity * 2)
        val outputCapacity = window + hopFrames + MAX_BLOCK_FRAMES
        if (output.size != outputCapacity * 2) output = FloatArray(outputCapacity * 2)
        if (heldTail.size != overlap * 2) heldTail = FloatArray(overlap * 2)
        inputHead = 0
        inputCount = 0
        outputHead = 0
        outputCount = 0
        hasTail = false
    }

    private fun separateWindow(window: FloatArray, frames: Int, expectedGeneration: Int) {
        try {
            val attached = separator
            if (attached == null) return
            val instrumental = runCatching { attached.separate(window, frames) }
                .onFailure { Log.w(TAG, "Karaoke separation failed; playing the window unchanged", it) }
                .getOrNull()
            val mixed = mixWindow(window, instrumental, vocalGain)
            synchronized(lock) {
                if (generation.get() == expectedGeneration && frames == windowFrames) {
                    appendWindowOutputLocked(mixed)
                }
            }
        } finally {
            synchronized(lock) {
                inFlight = false
                inFlightSinceNanos = 0L
            }
        }
    }

    /**
     * `instrumental + (mix - instrumental) * gain`, which is the mix itself at
     * gain 1 and the instrumental alone at 0. A separator that answered with
     * nothing (or with the wrong length) leaves the window untouched.
     */
    private fun mixWindow(original: FloatArray, instrumental: FloatArray?, gain: Float): FloatArray {
        if (instrumental == null || instrumental.size != original.size) return original.copyOf()
        val mixed = FloatArray(original.size)
        for (index in original.indices) {
            mixed[index] = instrumental[index] + (original[index] - instrumental[index]) * gain
        }
        return mixed
    }

    /**
     * Queues one separated window, blending its head with the tail held back
     * from the previous one. The first window has nothing to blend with and
     * simply emits its non-overlapping part.
     */
    private fun appendWindowOutputLocked(mixed: FloatArray) {
        val overlap = overlapFrames
        if (overlap == 0) {
            appendOutputLocked(mixed, 0, windowFrames)
            return
        }
        if (hasTail) {
            val blended = FloatArray(overlap * 2)
            for (frame in 0 until overlap) {
                // 0 at the seam, 1 at the end: the old tail fades out exactly
                // as the new window's estimate fades in.
                val weight = (0.5 - 0.5 * cos(PI * frame / overlap)).toFloat()
                for (channel in 0 until 2) {
                    val index = frame * 2 + channel
                    blended[index] = heldTail[index] * (1f - weight) + mixed[index] * weight
                }
            }
            appendOutputLocked(blended, 0, overlap)
            appendOutputLocked(mixed, overlap, windowFrames - 2 * overlap)
        } else {
            appendOutputLocked(mixed, 0, windowFrames - overlap)
        }
        System.arraycopy(mixed, (windowFrames - overlap) * 2, heldTail, 0, overlap * 2)
        hasTail = true
    }

    private fun appendInputLocked(samples: FloatArray, frames: Int) {
        val capacity = input.size / 2
        if (capacity <= 0 || frames <= 0) return
        if (frames > capacity) {
            // A block larger than the whole ring cannot be kept; take its tail.
            appendInputLocked(samples, frames - capacity, capacity, capacity)
            return
        }
        val overflow = inputCount + frames - capacity
        if (overflow > 0) {
            inputHead = (inputHead + overflow) % capacity
            inputCount -= overflow
        }
        appendInputLocked(samples, 0, frames, capacity)
    }

    private fun appendInputLocked(samples: FloatArray, sourceFrame: Int, frames: Int, capacity: Int) {
        var write = (inputHead + inputCount) % capacity
        var remaining = frames
        var read = sourceFrame
        while (remaining > 0) {
            val chunk = minOf(remaining, capacity - write)
            System.arraycopy(samples, read * 2, input, write * 2, chunk * 2)
            write = (write + chunk) % capacity
            read += chunk
            remaining -= chunk
        }
        inputCount += frames
    }

    /** Copies one window out of the ring and advances by a hop, keeping the overlap. */
    private fun takeWindowLocked(): FloatArray {
        val capacity = input.size / 2
        val window = FloatArray(windowFrames * 2)
        var read = inputHead
        var offset = 0
        var remaining = windowFrames
        while (remaining > 0) {
            val chunk = minOf(remaining, capacity - read)
            System.arraycopy(input, read * 2, window, offset * 2, chunk * 2)
            read = (read + chunk) % capacity
            offset += chunk
            remaining -= chunk
        }
        inputHead = (inputHead + hopFrames) % capacity
        inputCount -= hopFrames
        return window
    }

    private fun appendOutputLocked(samples: FloatArray, sourceFrame: Int, frames: Int) {
        if (frames <= 0) return
        val capacity = output.size / 2
        if (capacity <= 0) return
        if (frames > capacity) {
            appendOutputLocked(samples, sourceFrame + frames - capacity, capacity)
            return
        }
        val overflow = outputCount + frames - capacity
        if (overflow > 0) {
            outputHead = (outputHead + overflow) % capacity
            outputCount -= overflow
        }
        var write = (outputHead + outputCount) % capacity
        var remaining = frames
        var read = sourceFrame
        while (remaining > 0) {
            val chunk = minOf(remaining, capacity - write)
            System.arraycopy(samples, read * 2, output, write * 2, chunk * 2)
            write = (write + chunk) % capacity
            read += chunk
            remaining -= chunk
        }
        outputCount += frames
    }

    private fun drainOutputLocked(destination: FloatArray, maxFrames: Int): Int {
        val frames = minOf(maxFrames, outputCount)
        if (frames <= 0) return 0
        val capacity = output.size / 2
        var read = outputHead
        var offset = 0
        var remaining = frames
        while (remaining > 0) {
            val chunk = minOf(remaining, capacity - read)
            System.arraycopy(output, read * 2, destination, offset * 2, chunk * 2)
            read = (read + chunk) % capacity
            offset += chunk
            remaining -= chunk
        }
        outputHead = (outputHead + frames) % capacity
        outputCount -= frames
        return frames
    }

    companion object {
        private const val TAG = "KaraokeProcessor"

        /** Quiet enough to sing over, loud enough to find the melody. */
        const val DEFAULT_VOCAL_GAIN = 0.15f

        const val DEFAULT_WINDOW_SECONDS = 4f
        const val DEFAULT_OVERLAP_SECONDS = 0.5f

        /** The largest block the sink is ever configured with. */
        private const val MAX_BLOCK_FRAMES = 8192

        /**
         * How long one window may be in flight before the stage gives up. The
         * window itself is several seconds of audio, so this is only reached by
         * a separator that cannot keep up with the stream.
         */
        private const val STALL_TIMEOUT_MS = 6_000L

        private fun defaultExecutor(): Executor =
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "karaoke-separation").apply { isDaemon = true }
            }
    }
}
