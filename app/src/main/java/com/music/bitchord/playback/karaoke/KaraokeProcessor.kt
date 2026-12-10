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
            fast.vocalGain = field
        }

    /** Which answer this stage is giving: the model's, or the filter's. */
    enum class Mode { Model, Fast }

    @Volatile
    var mode: Mode = Mode.Model
        private set

    /**
     * Measured separation speed as a multiple of real time, 0 until the first
     * window has been timed. Below 1 the model cannot keep up with the song,
     * which is what decides [Mode].
     */
    @Volatile
    var speedFactor: Float = 0f
        private set

    /** The filter used instead of the model when the model cannot keep up. */
    private val fast = FastVocalCut()

    /** The separator, once the model is on disk and its session is open. */
    @Volatile
    private var separator: KaraokeSeparator? = null

    /**
     * Told when the separator starts failing, and again with null when a window
     * comes back, so the settings row can say which of the two it is.
     */
    @Volatile
    var onSeparationProblem: ((String?) -> Unit)? = null

    @Volatile
    private var lastProblem: String? = null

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

    /**
     * True while this stage is actually changing the signal. The sink reads it
     * to decide whether it may receive fewer frames than it is given.
     */
    val isActive: Boolean
        get() = enabled && stereo && windowFrames > 0 &&
            (mode == Mode.Model && separator != null || pendingOutputFrames() > 0)

    private fun pendingOutputFrames(): Int = synchronized(lock) { outputCount }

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
     * The wait is a real one: the sink is told to come back later, and the
     * renderer's clock does not move while nothing has been written, so the
     * song resumes where it stopped rather than further in. Giving up on the
     * wait instead -- handing the mix back mid-stream -- moves every later
     * block's timestamp by however much audio was held, which is a jump in the
     * track, so there is no deadline here at all.
     */
    fun hasRoom(frames: Int): Boolean {
        // Only the model holds frames back; the filter answers every block.
        if (mode != Mode.Model) return true
        return synchronized(lock) {
            input.size / 2 == 0 || inputCount + frames <= input.size / 2
        }
    }

    /**
     * Times the separator on silence and records the result, so the service can
     * decide whether the model may sit in the pipeline at all.
     *
     * A model that answers slower than the song plays cannot: the stage would
     * hold audio for ever and the track would never catch up. The first
     * inference of a session is the slowest, so a measurement below real time
     * is repeated before it is believed.
     *
     * Returns the measured multiple of real time, or 0 when nothing could be
     * measured.
     */
    fun probe(separator: KaraokeSeparator): Float {
        val frames = separator.windowFrames
        if (frames <= 0 || sampleRate <= 0) return 0f
        val silence = FloatArray(frames * 2)
        var factor = measure(separator, silence, frames) ?: return 0f
        if (factor < KEEP_UP_FACTOR) factor = measure(separator, silence, frames) ?: return 0f
        speedFactor = factor
        return factor
    }

    /** Switches the stage to the model or to the filter for this session. */
    fun setMode(next: Mode) {
        if (mode == next) return
        mode = next
        if (next == Mode.Fast) {
            // Whatever is already separated still has to reach the sink, so the
            // ring is left to drain; [isActive] stays true until it has.
            synchronized(lock) { inFlight = false }
        }
    }

    private fun measure(separator: KaraokeSeparator, window: FloatArray, frames: Int): Float? {
        val started = System.nanoTime()
        val answered = runCatching { separator.separate(window, frames) }.getOrNull() != null
        val seconds = (System.nanoTime() - started) / 1_000_000_000.0
        if (!answered || seconds <= 0.0) return null
        return ((frames.toDouble() / sampleRate) / seconds).toFloat()
    }

    /** Replaces the separator; null detaches it and returns the stage to bypass. */
    fun attach(separator: KaraokeSeparator?) {
        val previous = this.separator
        this.separator = separator
        if (previous !== separator) runCatching { previous?.close() }
        synchronized(lock) { rebuildSizes() }
        clearPipeline()
    }

    fun release() {
        attach(null)
    }

    override fun configure(sampleRate: Int, channelCount: Int) {
        this.sampleRate = sampleRate
        this.stereo = channelCount == 2
        fast.configure(sampleRate, channelCount)
        fast.enabled = true
        synchronized(lock) { rebuildSizes() }
        clearPipeline()
    }

    override fun process(block: AudioBlock) {
        if (block.frameCount == 0) return
        if (!enabled || !stereo) return
        if (mode != Mode.Model) {
            // Anything the model already produced goes out first, then the
            // filter takes over block by block.
            val produced = synchronized(lock) { drainOutputLocked(block.samples, block.frameCount) }
            if (produced > 0) {
                block.setFrameCount(produced)
                return
            }
            fast.process(block)
            return
        }
        if (separator == null) return

        val frames = block.frameCount
        val expectedGeneration = generation.get()
        var window: FloatArray? = null
        synchronized(lock) {
            appendInputLocked(block.samples, frames)
            if (!inFlight && inputCount >= windowFrames) {
                window = takeWindowLocked()
                inFlight = true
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

    override fun flush() {
        clearPipeline()
        fast.flush()
    }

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
            windowFrames = 0
            overlapFrames = 0
            hopFrames = 0
            sampleRate = 0
            stereo = false
        }
        fast.reset()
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
            val started = System.nanoTime()
            val attempt = runCatching { attached.separate(window, frames) }
            noteSpeed(frames, System.nanoTime() - started)
            attempt.exceptionOrNull()?.let {
                Log.w(TAG, "Karaoke separation failed; playing the window unchanged", it)
            }
            val instrumental = attempt.getOrNull()
            val problem = when {
                attempt.isFailure -> attempt.exceptionOrNull()?.message ?: "separation failed"
                instrumental == null -> "the model answered with nothing"
                else -> null
            }
            if (problem != lastProblem) {
                lastProblem = problem
                runCatching { onSeparationProblem?.invoke(problem) }
            }
            val mixed = mixWindow(window, instrumental, vocalGain)
            synchronized(lock) {
                if (generation.get() == expectedGeneration && frames == windowFrames) {
                    appendWindowOutputLocked(mixed)
                }
            }
        } finally {
            synchronized(lock) { inFlight = false }
        }
    }

    private fun noteSpeed(frames: Int, nanos: Long) {
        if (sampleRate <= 0 || nanos <= 0L) return
        val seconds = nanos / 1_000_000_000.0
        val factor = ((frames.toDouble() / sampleRate) / seconds).toFloat()
        val previous = speedFactor
        speedFactor = if (previous <= 0f) factor else previous * 0.7f + factor * 0.3f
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
         * Below this multiple of real time the model cannot live in the
         * pipeline; a device that separates at 1.0x exactly is at the edge and
         * is treated as unable, because any hiccup leaves it behind for good.
         */
        const val KEEP_UP_FACTOR = 1.05f

        private fun defaultExecutor(): Executor =
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "karaoke-separation").apply { isDaemon = true }
            }
    }
}
